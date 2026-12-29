//! One poller per worker. Kotlin owns the reactor handle and borrows the waker
//! separately. Sockets and event storage never cross the FFI boundary.
mod rpc;
use mio::net::{TcpListener, TcpStream};
#[cfg(feature = "postgres")]
use mio::unix::SourceFd;
use mio::{Events, Interest, Poll, Token, Waker};
use socket2::{Domain, Socket, Type};
use std::collections::HashMap;
use std::ffi::{c_char, CStr};
use std::io::{self, ErrorKind, Read, Write};
use std::net::ToSocketAddrs;
use std::ptr;
use std::slice;
use std::sync::Arc;
use std::time::Duration;

const WAKE: Token = Token(0);
const ACCEPT: Token = Token(1);
const BATCH: usize = 64;
struct Reactor {
    poll: Poll,
    wake: Arc<Waker>,
    listener: TcpListener,
    streams: HashMap<usize, TcpStream>,
    events: Events,
    next: usize,
}

impl Reactor {
    fn open(listener: std::net::TcpListener) -> io::Result<*mut Self> {
        listener.set_nonblocking(true)?;
        let mut listener = TcpListener::from_std(listener);
        let poll = Poll::new()?;
        poll.registry()
            .register(&mut listener, ACCEPT, Interest::READABLE)?;
        let wake = Arc::new(Waker::new(poll.registry(), WAKE)?);
        Ok(Box::into_raw(Box::new(Self {
            poll,
            wake,
            listener,
            streams: HashMap::new(),
            events: Events::with_capacity(BATCH),
            next: 2,
        })))
    }

    fn accept(&mut self) -> io::Result<i32> {
        let (mut stream, _) = self.listener.accept()?;
        stream.set_nodelay(true)?;
        // Never reuse a token within an event batch, including after fd reuse.
        while self.streams.contains_key(&self.next) {
            self.next = (self.next - 1) % (1 << 28) + 2;
        }
        let id = self.next;
        self.next = (self.next - 1) % (1 << 28) + 2;
        self.poll.registry().register(
            &mut stream,
            Token(id),
            Interest::READABLE | Interest::WRITABLE,
        )?;
        self.streams.insert(id, stream);
        Ok(id as i32)
    }
}

// All pointer arguments below follow transport.h. No buffer address survives a call.
#[no_mangle]
unsafe extern "C" fn kt_listen(host: *const c_char, port: i32) -> *mut Reactor {
    let bind = || {
        let name = CStr::from_ptr(host).to_str().ok()?;
        let address = (name, u16::try_from(port).ok()?)
            .to_socket_addrs()
            .ok()?
            .next()?;
        let socket = Socket::new(Domain::for_address(address), Type::STREAM, None).ok()?;
        if address.is_ipv6() {
            socket.set_only_v6(true).ok()?;
        }
        socket.set_reuse_address(true).ok()?;
        socket.bind(&address.into()).ok()?;
        socket.listen(1024).ok()?;
        Reactor::open(socket.into()).ok()
    };
    bind().unwrap_or(ptr::null_mut())
}

#[no_mangle]
unsafe extern "C" fn kt_split(owner: &Reactor) -> *mut Reactor {
    socket2::SockRef::from(&owner.listener)
        .try_clone()
        .and_then(|socket| Reactor::open(socket.into()))
        .unwrap_or(ptr::null_mut())
}

#[no_mangle]
extern "C" fn kt_port(owner: &Reactor) -> i32 {
    owner
        .listener
        .local_addr()
        .map_or(-1, |a| i32::from(a.port()))
}

#[no_mangle]
extern "C" fn kt_waker(owner: &Reactor) -> *const Waker {
    &*owner.wake
}

#[no_mangle]
extern "C" fn kt_notify(waker: &Waker) {
    let _ = waker.wake();
}

// PostgreSQL owns the descriptor. A separate token range distinguishes a
// borrowed read wait from an HTTP connection, even when descriptors are reused.
#[cfg(feature = "postgres")]
const PG: usize = 1 << 30;

#[cfg(feature = "postgres")]
#[no_mangle]
extern "C" fn kt_pg_watch(owner: &Reactor, fd: i32, token: i32) -> i32 {
    if fd < 0 || !(1..PG as i32).contains(&token) {
        return -1;
    }
    owner
        .poll
        .registry()
        .register(
            &mut SourceFd(&fd),
            Token(PG + token as usize),
            Interest::READABLE,
        )
        .map_or(-1, |_| 0)
}

#[cfg(feature = "postgres")]
#[no_mangle]
extern "C" fn kt_pg_unwatch(owner: &Reactor, fd: i32) -> i32 {
    owner
        .poll
        .registry()
        .deregister(&mut SourceFd(&fd))
        .map_or(-1, |_| 0)
}

#[no_mangle]
unsafe extern "C" fn kt_poll(owner: &mut Reactor, millis: i32, out: *mut i32, count: i32) -> i32 {
    if count < BATCH as i32 || millis < 0 {
        return -1;
    }
    let timeout = Duration::from_millis(millis as u64);
    if let Err(error) = owner.poll.poll(&mut owner.events, Some(timeout)) {
        return if error.kind() == ErrorKind::Interrupted {
            0
        } else {
            -1
        };
    }
    let mut n = 0;
    for event in &owner.events {
        let value = match event.token() {
            WAKE => continue,
            ACCEPT => 1,
            #[cfg(feature = "postgres")]
            Token(id) if id >= PG => -((id - PG) as i32),
            Token(id) => {
                let read = event.is_readable() || event.is_read_closed();
                let write = event.is_writable();
                let tag = (id as i32 + 1) << 2;
                if event.is_error() || event.is_write_closed() {
                    // No flags means reset. A read-side FIN alone still allows a response.
                    tag
                } else if read || write {
                    tag | (write as i32) << 1 | read as i32
                } else {
                    continue;
                }
            }
        };
        out.add(n).write(value);
        n += 1;
    }
    n as i32
}

#[no_mangle]
extern "C" fn kt_accept(owner: &mut Reactor) -> i32 {
    match owner.accept() {
        Ok(id) => id,
        Err(e) if e.kind() == ErrorKind::WouldBlock => -1,
        Err(_) => -2,
    }
}

#[no_mangle]
unsafe extern "C" fn kt_endpoint(
    owner: &Reactor,
    id: i32,
    remote: i32,
    address: *mut u8,
    capacity: i32,
) -> i32 {
    let Some(s) = owner.streams.get(&(id as usize)) else {
        return -1;
    };
    let Ok(addr) = (if remote != 0 {
        s.peer_addr()
    } else {
        s.local_addr()
    }) else {
        return -1;
    };
    let ip = addr.ip().to_string();
    if ip.len() as i32 >= capacity {
        return -1;
    }
    ptr::copy_nonoverlapping(ip.as_ptr(), address, ip.len());
    address.add(ip.len()).write(0);
    i32::from(addr.port())
}

#[no_mangle]
unsafe extern "C" fn kt_transfer(
    owner: &mut Reactor,
    id: i32,
    data: *mut u8,
    n: i32,
    writing: i32,
) -> i32 {
    let Some(s) = owner.streams.get_mut(&(id as usize)) else {
        return -1;
    };
    if n <= 0 {
        return -1;
    }
    loop {
        let result = if writing == 0 {
            s.read(slice::from_raw_parts_mut(data, n as usize))
        } else {
            s.write(slice::from_raw_parts(data, n as usize))
        };
        match result {
            Ok(size) => return size as i32,
            Err(e) if e.kind() == ErrorKind::Interrupted => continue,
            Err(e) if e.kind() == ErrorKind::WouldBlock => return -2,
            Err(_) => return -1,
        }
    }
}

#[no_mangle]
extern "C" fn kt_disconnect(owner: &mut Reactor, id: i32) {
    if let Some(mut stream) = owner.streams.remove(&(id as usize)) {
        let _ = owner.poll.registry().deregister(&mut stream);
    }
}

#[no_mangle]
unsafe extern "C" fn kt_release(owner: *mut Reactor) {
    drop(Box::from_raw(owner));
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CString;

    #[cfg(feature = "postgres")]
    #[test]
    fn borrowed_read_can_be_unregistered_and_rearmed() {
        use std::os::fd::AsRawFd;
        use std::os::unix::net::UnixStream;
        let host = CString::new("127.0.0.1").unwrap();
        let ptr = unsafe { kt_listen(host.as_ptr(), 0) };
        assert!(!ptr.is_null());
        let mut worker = unsafe { Box::from_raw(ptr) };
        let (mut reader, mut writer) = UnixStream::pair().unwrap();
        let fd = reader.as_raw_fd();
        assert_eq!(kt_pg_watch(&worker, fd, 0), -1);
        assert_eq!(kt_pg_watch(&worker, fd, 9), 0);
        assert_eq!(kt_pg_unwatch(&worker, fd), 0);
        assert_eq!(kt_pg_watch(&worker, fd, 10), 0);
        writer.write_all(b"x").unwrap();
        let mut events = [0; BATCH];
        assert_eq!(
            unsafe { kt_poll(&mut worker, 1000, events.as_mut_ptr(), BATCH as i32) },
            1
        );
        assert_eq!(events[0], -10);
        assert_eq!(kt_pg_unwatch(&worker, fd), 0);
        drop(worker);
        let mut data = [0];
        reader.read_exact(&mut data).unwrap();
        assert_eq!(&data, b"x");
    }

    #[test]
    fn split_listener_survives_owner_and_rejects_stale_tokens() {
        let host = CString::new("127.0.0.1").unwrap();
        let first = unsafe { kt_listen(host.as_ptr(), 0) };
        assert!(!first.is_null());
        let other = unsafe { kt_split(&*first) };
        assert!(!other.is_null());
        let mut worker = unsafe { Box::from_raw(other) };
        let port = kt_port(&worker);
        assert_eq!(port, kt_port(unsafe { &*first }));
        unsafe { kt_release(first) };
        let mut stale = None;
        for _ in 0..2 {
            let mut client = std::net::TcpStream::connect(("127.0.0.1", port as u16)).unwrap();
            client.write_all(b"ok").unwrap();
            let mut events = [0; BATCH];
            let count = unsafe { kt_poll(&mut worker, 1000, events.as_mut_ptr(), BATCH as i32) };
            assert!(count > 0 && events[..count as usize].contains(&1));
            let id = kt_accept(&mut worker);
            assert!(id >= 2);
            assert_eq!(kt_accept(&mut worker), -1);
            let mut data = [0u8; 2];
            if let Some(old) = stale {
                assert_ne!(id, old);
                assert_eq!(
                    unsafe { kt_transfer(&mut worker, old, data.as_mut_ptr(), 2, 0) },
                    -1
                );
            }
            let mut n = 0;
            while n < 2 {
                let size = unsafe {
                    kt_transfer(&mut worker, id, data[n..].as_mut_ptr(), (2 - n) as i32, 0)
                };
                if size == -2 {
                    assert!(
                        unsafe { kt_poll(&mut worker, 1000, events.as_mut_ptr(), BATCH as i32) }
                            > 0
                    );
                } else {
                    assert!(size > 0);
                    n += size as usize;
                }
            }
            assert_eq!(&data, b"ok");
            kt_disconnect(&mut worker, id);
            stale = Some(id);
        }
    }
}
