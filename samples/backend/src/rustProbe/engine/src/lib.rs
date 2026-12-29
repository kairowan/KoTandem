//! One-shot loopback fixture. A Kotlin thread drives each current-thread Tokio runtime.
//! Byte slices are borrowed only inside the callback. Replies own a separate one-shot
//! channel, so a late completion can never target a reused connection.
use http_body_util::{BodyExt, Full, Limited};
use hyper::body::{Bytes, Incoming};
use hyper::server::conn::http1;
use hyper::service::service_fn;
use hyper::{Request, Response, StatusCode};
use hyper_util::rt::{TokioIo, TokioTimer};
use serde::{Deserialize, Serialize};
use std::cell::Cell;
use std::convert::Infallible;
use std::ffi::c_void;
use std::io;
use std::net::TcpListener;
use std::os::fd::BorrowedFd;
use std::ptr;
use std::rc::Rc;
use std::slice;
use std::sync::{Arc, Barrier, OnceLock};
use std::time::Duration;
use subtle::ConstantTimeEq;
use tokio::io::unix::AsyncFd;
use tokio::net::TcpStream;
use tokio::signal::unix::{signal, SignalKind};
use tokio::sync::{mpsc, oneshot, OwnedSemaphorePermit, Semaphore};
use tokio::task::{spawn_local, LocalSet};
use tokio::time::timeout;

const WORKERS: usize = 4;
const LIMIT: usize = 32;
const DEADLINE: Duration = Duration::from_secs(10);
type Handle = *mut c_void;
type Call = extern "C" fn(Handle, Handle, *const i8, i32);
type Resume = extern "C" fn(Handle, i32);
type Answer = Response<Full<Bytes>>;
type Sender = mpsc::UnboundedSender<usize>;
type Client = mpsc::Sender<std::net::TcpStream>;
static POST: [OnceLock<Sender>; WORKERS] = [const { OnceLock::new() }; WORKERS];
static CLIENT: [OnceLock<Client>; WORKERS] = [const { OnceLock::new() }; WORKERS];
static READY: OnceLock<Barrier> = OnceLock::new();
static TOKEN: OnceLock<Vec<u8>> = OnceLock::new();

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Lookup {
    id: String,
}

#[derive(Serialize)]
struct Profile<'a> {
    id: &'a str,
    username: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    avatar: Option<&'a str>,
}

struct Reply {
    send: Cell<Option<oneshot::Sender<Answer>>>,
    _permit: OwnedSemaphorePermit,
}

// Both the Hyper handler and Kotlin own one strong reference on this thread. The
// address stays unique until both sides finish, even when a connection disappears.
struct Pending<'a> {
    worker: &'a Worker,
    reply: Rc<Reply>,
}

impl Drop for Pending<'_> {
    fn drop(&mut self) {
        if Rc::strong_count(&self.reply) > 1 {
            let token = Rc::as_ptr(&self.reply) as Handle;
            (self.worker.call)(self.worker.state, token, ptr::null(), -2);
        }
    }
}

fn response(code: StatusCode, data: Bytes) -> Answer {
    let mut answer = Response::new(Full::new(data));
    *answer.status_mut() = code;
    answer.headers_mut().insert(
        "content-type",
        hyper::header::HeaderValue::from_static("application/json"),
    );
    answer
}

// Safety: pointers come from Kotlin pinned arrays valid for the duration of the call.
unsafe fn bytes<'a>(data: *const i8, len: i32) -> &'a [u8] {
    if len == 0 {
        &[]
    } else {
        slice::from_raw_parts(data.cast(), len as usize)
    }
}

// Safety: exactly one completion for each opaque Reply passed to Kotlin.
unsafe fn finish(reply: Handle, answer: Answer) {
    let slot = Rc::from_raw(reply.cast::<Reply>());
    // The peer may already have disconnected. Dropping the response releases its buffer.
    let _ = slot.send.take().unwrap().send(answer);
}

#[no_mangle]
unsafe extern "C" fn kt_reply(reply: Handle, status: i32, body: *const i8, len: i32) {
    let code = StatusCode::from_u16(status as u16).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
    finish(
        reply,
        response(code, Bytes::copy_from_slice(bytes(body, len))),
    );
}

#[no_mangle]
unsafe extern "C" fn kt_profile(
    reply: Handle,
    id: *const i8,
    ni: i32,
    name: *const i8,
    nn: i32,
    avatar: *const i8,
    na: i32,
) {
    let encode = || {
        let text = |data, n| std::str::from_utf8(bytes(data, n)).ok();
        let value = Profile {
            id: text(id, ni)?,
            username: text(name, nn)?,
            avatar: if na < 0 {
                None
            } else {
                Some(text(avatar, na)?)
            },
        };
        serde_json::to_vec(&value).ok()
    };
    let answer = match encode() {
        Some(data) => response(StatusCode::OK, data.into()),
        None => response(StatusCode::INTERNAL_SERVER_ERROR, Bytes::new()),
    };
    finish(reply, answer);
}

#[derive(Clone)]
struct Worker {
    state: Handle,
    call: Call,
    typed: bool,
    pending: Arc<Semaphore>,
}

impl Worker {
    fn dispatch(
        &self,
        permit: OwnedSemaphorePermit,
        input: Option<&[u8]>,
    ) -> (Pending<'_>, oneshot::Receiver<Answer>) {
        let (send, receive) = oneshot::channel();
        let reply = Rc::new(Reply {
            send: Cell::new(Some(send)),
            _permit: permit,
        });
        let slot = Rc::into_raw(reply.clone()) as Handle;
        let (data, len) = input.map_or((ptr::null(), -1), |b| (b.as_ptr().cast(), b.len() as i32));
        (self.call)(self.state, slot.cast(), data, len);
        (
            Pending {
                worker: self,
                reply,
            },
            receive,
        )
    }

    async fn request(&self, req: Request<Incoming>) -> Result<Answer, StatusCode> {
        if req.method() != "POST" || req.uri() != "/rpc/v1.user.get" {
            return Err(StatusCode::NOT_FOUND);
        }
        let mut headers = req.headers().get_all("authorization").iter();
        let auth = headers.next().ok_or(StatusCode::UNAUTHORIZED)?;
        if headers.next().is_some() || !bool::from(auth.as_bytes().ct_eq(TOKEN.get().unwrap())) {
            return Err(StatusCode::UNAUTHORIZED);
        }
        let data = timeout(DEADLINE, Limited::new(req.into_body(), 65536).collect())
            .await
            .map_err(|_| StatusCode::REQUEST_TIMEOUT)?
            .map_err(|_| StatusCode::PAYLOAD_TOO_LARGE)?
            .to_bytes();
        // Serde also accepts positional arrays for structs. The RPC requires an object.
        if data.iter().find(|b| !b.is_ascii_whitespace()) != Some(&b'{') {
            return Err(StatusCode::BAD_REQUEST);
        }
        // Incomplete bodies hold a connection slot, never a Kotlin shutdown permit.
        let permit = self
            .pending
            .clone()
            .try_acquire_owned()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let (_pending, result) = if self.typed {
            let lookup: Lookup =
                serde_json::from_slice(&data).map_err(|_| StatusCode::BAD_REQUEST)?;
            self.dispatch(permit, Some(lookup.id.as_bytes()))
        } else {
            self.dispatch(permit, Some(&data))
        };
        timeout(Duration::from_secs(5), result)
            .await
            .map_err(|_| StatusCode::GATEWAY_TIMEOUT)?
            .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)
    }

    async fn serve(self, stream: TcpStream, _connection: OwnedSemaphorePermit) {
        let handler = service_fn(move |req| {
            let worker = self.clone();
            async move {
                Ok::<_, Infallible>(
                    worker
                        .request(req)
                        .await
                        .unwrap_or_else(|code| response(code, Bytes::new())),
                )
            }
        });
        let _ = http1::Builder::new()
            .timer(TokioTimer::new())
            .header_read_timeout(DEADLINE)
            .max_buf_size(16384)
            .max_headers(64)
            .serve_connection(TokioIo::new(stream), handler)
            .await;
    }
}

// Each worker has one DB connection. Distribute persistent clients once at accept time.
async fn accept(listener: tokio::net::TcpListener) {
    let mut index = 0;
    while let Ok((socket, _)) = listener.accept().await {
        if let Ok(stream) = socket.into_std() {
            let _ = CLIENT[index].get().unwrap().try_send(stream);
            index = (index + 1) % WORKERS;
        }
    }
}

#[no_mangle]
unsafe extern "C" fn kt_bind(token: *const i8, len: i32) -> i32 {
    if len < 1 || TOKEN.set([b"Bearer ", bytes(token, len)].concat()).is_err() {
        return -1;
    }
    0
}

#[no_mangle]
extern "C" fn kt_post(index: i32, task: Handle) {
    POST[index as usize]
        .get()
        .unwrap()
        .send(task as usize)
        .expect("worker closed");
}

// A bounded wait lets Kotlin recheck cancellation. The duplicate is dropped before
// resuming the connection owner. No libpq state or Kotlin objects are owned by Tokio.
#[no_mangle]
unsafe extern "C" fn kt_readable(fd: i32, task: Handle, resume: Resume) {
    let owned = BorrowedFd::borrow_raw(fd).try_clone_to_owned();
    spawn_local(async move {
        let wait = async {
            // OwnedFd keeps its descriptor stable and owns the duplicate until deregistration.
            let socket = unsafe { AsyncFd::register(owned?) }.map_err(io::Error::from)?;
            let _ready = socket.readable().await?;
            Ok::<(), io::Error>(())
        };
        let result = match timeout(Duration::from_millis(10), wait).await {
            Ok(Err(_)) => -1,
            _ => 0,
        };
        resume(task, result);
    });
}

async fn run(index: usize, worker: Worker, resume: Resume) -> io::Result<()> {
    let mut shutdown = signal(SignalKind::terminate())?;
    let (send, mut queue) = mpsc::unbounded_channel();
    let (clients, mut incoming) = mpsc::channel(LIMIT);
    POST[index].set(send).unwrap();
    CLIENT[index].set(clients).unwrap();
    READY.get_or_init(|| Barrier::new(WORKERS)).wait();
    if index == 0 {
        let listener = TcpListener::bind(("127.0.0.1", 0))?;
        listener.set_nonblocking(true)?;
        let port = listener.local_addr()?.port();
        spawn_local(accept(tokio::net::TcpListener::from_std(listener)?));
        println!("{{\"event\":\"server.ready\",\"port\":{port}}}");
    }
    let slots = Arc::new(Semaphore::new(LIMIT));
    loop {
        tokio::select! {
            _ = shutdown.recv() => break,
            Some(item) = queue.recv() => resume(item as Handle, 0),
            Some(socket) = incoming.recv() => {
                if let Ok(slot) = slots.clone().try_acquire_owned() {
                    if let Ok(stream) = TcpStream::from_std(socket) {
                        if stream.set_nodelay(true).is_ok() {
                            spawn_local(worker.clone().serve(stream, slot));
                        }
                    }
                }
            }
        }
    }
    // Prevent new calls, drain Kotlin requests, then close the pool on its owner loop.
    let drained = worker.pending.clone().acquire_many_owned(LIMIT as u32);
    tokio::pin!(drained);
    let mut permits = loop {
        tokio::select! {
            value = &mut drained => break value.unwrap(),
            Some(item) = queue.recv() => resume(item as Handle, 0),
        }
    };
    worker.pending.close();
    let (_closing, mut closed) = worker.dispatch(permits.split(1).unwrap(), None);
    loop {
        tokio::select! {
            answer = &mut closed => return match answer {
                Ok(response) if response.status().is_success() => Ok(()),
                _ => Err(io::Error::other("Kotlin pool shutdown failed")),
            },
            Some(item) = queue.recv() => resume(item as Handle, 0),
        }
    }
}

#[no_mangle]
extern "C" fn kt_run(index: i32, typed: i32, state: Handle, request: Call, resume: Resume) -> i32 {
    let worker = Worker {
        state,
        call: request,
        typed: typed != 0,
        pending: Arc::new(Semaphore::new(LIMIT)),
    };
    let Ok(rt) = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    else {
        return -1;
    };
    match LocalSet::new().block_on(&rt, run(index as usize, worker, resume)) {
        Ok(()) => 0,
        Err(_) => -1,
    }
}
