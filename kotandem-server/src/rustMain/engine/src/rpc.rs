//! Match a single JSON frame with complete headers and possibly a partial body.
//! Ambiguous framing or negotiation leaves every byte available to Ktor.
use std::io::Write;
use std::slice;
use std::str;

fn parse(data: &[u8]) -> Option<[i32; 8]> {
    if !data.starts_with(b"POST /rpc/") {
        return None;
    }
    let mut headers = [httparse::EMPTY_HEADER; 6];
    let mut frame = httparse::Request::new(&mut headers);
    let httparse::Status::Complete(body) = frame.parse(data).ok()? else {
        return None;
    };
    let name = frame.path?.strip_prefix("/rpc/")?;
    if frame.version != Some(1)
        || name.is_empty()
        || name.len() > 128
        || !name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
        || !data[10 + name.len()..].starts_with(b" HTTP/1.1\r\n")
        || !data[..body]
            .split_inclusive(|b| *b == b'\n')
            .all(|line| line.ends_with(b"\r\n"))
    {
        return None;
    }
    let mut result = [10, name.len() as i32, 0, 0, 0, 0, body as i32, 0];
    let mut seen = 0;
    let mut length = 0;
    for header in frame.headers.iter() {
        let value = header.value;
        if value.is_empty() || !value.iter().all(|b| (32..=126).contains(b)) {
            return None;
        }
        let field = if header.name.eq_ignore_ascii_case("Host") {
            if !value
                .iter()
                .all(|b| b.is_ascii_alphanumeric() || b".-:[]".contains(b))
            {
                return None;
            }
            1
        } else if header.name.eq_ignore_ascii_case("Content-Type")
            && value.eq_ignore_ascii_case(b"application/json")
        {
            2
        } else if header.name.eq_ignore_ascii_case("Content-Length") {
            if !value.iter().all(u8::is_ascii_digit) || value[0] == b'0' {
                return None;
            }
            length = str::from_utf8(value).ok()?.parse::<usize>().ok()?;
            4
        } else if header.name.eq_ignore_ascii_case("Authorization") {
            result[2] = (value.as_ptr() as usize - data.as_ptr() as usize) as i32;
            result[3] = value.len() as i32;
            8
        } else if header.name.eq_ignore_ascii_case("Accept-Encoding")
            && value.eq_ignore_ascii_case(b"identity")
        {
            16
        } else if header.name.eq_ignore_ascii_case("Idempotency-Key") {
            result[4] = (value.as_ptr() as usize - data.as_ptr() as usize) as i32;
            result[5] = value.len() as i32;
            32
        } else {
            return None;
        };
        if seen & field != 0 {
            return None;
        }
        seen |= field;
    }
    if seen & 15 != 15 {
        return None;
    }
    let end = body.checked_add(length)?;
    if end < data.len() || end > i32::MAX as usize {
        return None;
    }
    if end == data.len() {
        str::from_utf8(&data[body..]).ok()?;
    }
    result[7] = end as i32;
    Some(result)
}

#[no_mangle]
unsafe extern "C" fn kt_read_rpc(
    owner: &mut super::Reactor,
    id: i32,
    data: *mut u8,
    capacity: i32,
    out: *mut [i32; 8],
) -> i32 {
    let n = super::kt_transfer(owner, id, data, capacity, 0);
    if n > 0 {
        let bytes = slice::from_raw_parts(data, n as usize);
        out.write(parse(bytes).unwrap_or_default());
    }
    n
}

#[no_mangle]
unsafe extern "C" fn kt_headers(
    out: *mut u8,
    capacity: i32,
    status_len: i32,
    request_len: i32,
    trace_len: i32,
    replay: i32,
    vary: i32,
    length: i32,
) -> i32 {
    if length < 0 || status_len <= 0 || request_len <= 0 || trace_len <= 0 {
        return -1;
    }
    let fields = i64::from(status_len) + i64::from(request_len) + i64::from(trace_len);
    if fields >= i64::from(capacity) {
        return -1;
    }
    let bytes = slice::from_raw_parts_mut(out, capacity as usize);
    let (mut sink, input) = bytes.split_at_mut(capacity as usize - fields as usize);
    let available = sink.len();
    if !input.iter().all(|b| (32..=126).contains(b)) {
        return -1;
    }
    let (status, ids) = input.split_at(status_len as usize);
    let (request, trace) = ids.split_at(request_len as usize);
    let mut encode = || -> std::io::Result<()> {
        sink.write_all(b"HTTP/1.1 ")?;
        sink.write_all(status)?;
        sink.write_all(
            b"\r\nContent-Type: application/json\r\nCache-Control: no-store\r\nX-Request-Id: ",
        )?;
        sink.write_all(request)?;
        sink.write_all(b"\r\nX-Trace-Id: ")?;
        sink.write_all(trace)?;
        if replay != 0 {
            sink.write_all(b"\r\nIdempotent-Replayed: true")?;
        }
        if vary != 0 {
            sink.write_all(b"\r\nVary: Accept-Encoding")?;
        }
        if status.starts_with(b"401 ") {
            sink.write_all(b"\r\nWWW-Authenticate: Bearer")?;
        }
        write!(sink, "\r\nVary: Accept\r\nContent-Length: {length}\r\n\r\n")
    };
    if encode().is_err() {
        return -1;
    }
    (available - sink.len()) as i32
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn header_fields_are_bounded_and_separate_from_output() {
        let mut bytes = [0u8; 512];
        let tail = b"401 Unauthorizedreqtrace";
        let begin = bytes.len() - tail.len();
        bytes[begin..].copy_from_slice(tail);
        let encode =
            |b: &mut [u8]| unsafe { kt_headers(b.as_mut_ptr(), b.len() as i32, 16, 3, 5, 0, 1, 7) };
        let n = encode(&mut bytes);
        assert!(n > 0);
        let header = str::from_utf8(&bytes[..n as usize]).unwrap();
        assert!(header.starts_with("HTTP/1.1 401 Unauthorized\r\n"));
        assert!(header.contains("X-Request-Id: req\r\nX-Trace-Id: trace\r\n"));
        assert!(header.contains("WWW-Authenticate: Bearer\r\n"));
        assert!(header.ends_with("Content-Length: 7\r\n\r\n"));
        assert_eq!(&bytes[begin..], tail);
        assert_eq!(encode(&mut bytes[begin..]), -1);
        assert_eq!(encode(&mut bytes[begin - 1..]), -1);
        bytes[begin + 16] = b'\r';
        assert_eq!(encode(&mut bytes), -1);
    }

    #[test]
    fn only_complete_unambiguous_json() {
        let input = "POST /rpc/v1.demo HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nAuthorization: Bearer a\r\nContent-Length: 2\r\n\r\n{}";
        let offsets = parse(input.as_bytes()).unwrap();
        assert_eq!(offsets[7] as usize, input.len());
        assert_eq!(
            &input[offsets[0] as usize..][..offsets[1] as usize],
            "v1.demo"
        );
        assert_eq!(
            &input[offsets[2] as usize..][..offsets[3] as usize],
            "Bearer a"
        );
        let keyed = input.replace("Host:", "Idempotency-Key: abc\r\nHost:");
        let parts = parse(keyed.as_bytes()).unwrap();
        assert_eq!(&keyed[parts[4] as usize..][..parts[5] as usize], "abc");
        assert_eq!(&offsets[4..6], &[0, 0]);
        for n in 0..input.len() {
            let frame = parse(&input.as_bytes()[..n]);
            assert_eq!(frame, (n >= input.len() - 2).then_some(offsets));
        }
        for extra in [
            "Content-Length: 2",
            "Transfer-Encoding: chunked",
            "Authorization: Bearer b",
            "X-Tenant-Id: one",
            "Accept: application/cbor",
            "Connection: close",
            "Expect: 100-continue",
        ] {
            let frame = input.replace("Host:", &format!("{extra}\r\nHost:"));
            assert!(parse(frame.as_bytes()).is_none());
        }
        assert!(parse(input.repeat(2).as_bytes()).is_none());
        assert!(parse(input.replace("\r\n", "\n").as_bytes()).is_none());
        let mut invalid = input.as_bytes().to_vec();
        invalid.pop();
        invalid.push(255);
        assert!(parse(&invalid).is_none());
    }
}
