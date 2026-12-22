//! ASCII handshake followed by raw little-endian signed 16-bit mono PCM.
//! Handshake: "PKARAOKE/1 <6-digit PIN> <sample-rate>\n"
//! Server response: "OK\n", "ERR AUTH\n", "ERR FORMAT\n", or "ERR BUSY\n".

pub const PORT: u16 = 8765;
pub const HANDSHAKE_MAX: usize = 96;

#[derive(Debug, PartialEq, Eq)]
pub enum HandshakeError {
    Format,
    Authentication,
}

#[derive(Debug, PartialEq, Eq)]
pub struct Handshake {
    pub rate: u32,
    pub diagnostics_id: Option<String>,
}

pub fn parse_handshake(line: &str, pin: &str) -> Result<Handshake, HandshakeError> {
    let mut parts = line.split_whitespace();
    let version = parts.next();
    if !matches!(version, Some("PKARAOKE/1" | "PKARAOKE/2")) {
        return Err(HandshakeError::Format);
    }
    let claimed_pin = parts.next().ok_or(HandshakeError::Format)?;
    let rate = parts
        .next()
        .and_then(|s| s.parse::<u32>().ok())
        .ok_or(HandshakeError::Format)?;
    let diagnostics_id = if version == Some("PKARAOKE/2") {
        let id = parts
            .next()
            .filter(|s| s.len() == 12 && s.bytes().all(|b| b.is_ascii_hexdigit()))
            .ok_or(HandshakeError::Format)?;
        Some(id.to_owned())
    } else {
        None
    };
    if parts.next().is_some() || !(8000..=96000).contains(&rate) {
        return Err(HandshakeError::Format);
    }
    if claimed_pin != pin {
        return Err(HandshakeError::Authentication);
    }
    Ok(Handshake {
        rate,
        diagnostics_id,
    })
}

pub const DIAG_HEADER_BYTES: usize = 26;
pub const MAX_PCM_BYTES: usize = 2048;

#[derive(Debug)]
pub struct DiagnosticFrame {
    pub len: usize,
    pub seq: u32,
    pub read_us: u64,
    pub send_us: u64,
    pub hello_rtt_us: u32,
}

impl DiagnosticFrame {
    pub fn parse(header: &[u8]) -> Option<Self> {
        let len = u16::from_be_bytes(header.get(..2)?.try_into().ok()?) as usize;
        if len == 0 || len > MAX_PCM_BYTES || len % 2 != 0 {
            return None;
        }
        let seq = u32::from_be_bytes(header.get(2..6)?.try_into().ok()?);
        let read_us = u64::from_be_bytes(header.get(6..14)?.try_into().ok()?);
        let send_us = u64::from_be_bytes(header.get(14..22)?.try_into().ok()?);
        let hello_rtt_us = u32::from_be_bytes(header.get(22..26)?.try_into().ok()?);
        (send_us >= read_us && send_us <= i64::MAX as u64).then_some(Self {
            len,
            seq,
            read_us,
            send_us,
            hello_rtt_us,
        })
    }

    /// Bounds relative to the handshake epochs, assuming negligible clock drift.
    /// Negative lower bounds are possible and are not negative network latency.
    pub fn arrival_bounds_us(&self, desktop_us: u64) -> (i64, i64) {
        let lower = (desktop_us.min(i64::MAX as u64) as i64).saturating_sub(self.send_us as i64);
        (lower, lower.saturating_add(self.hello_rtt_us as i64))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_valid_handshake() {
        assert_eq!(
            parse_handshake("PKARAOKE/1 123456 48000\n", "123456"),
            Ok(Handshake {
                rate: 48000,
                diagnostics_id: None
            })
        );
    }

    #[test]
    fn diagnostic_handshake_and_frame() {
        let hello = parse_handshake("PKARAOKE/2 123456 48000 123456abcdef", "123456").unwrap();
        assert_eq!(hello.diagnostics_id.as_deref(), Some("123456abcdef"));
        assert!(parse_handshake("PKARAOKE/2 123456 48000 ../../etc", "123456").is_err());
        let mut raw = [0u8; DIAG_HEADER_BYTES];
        raw[..2].copy_from_slice(&480u16.to_be_bytes());
        raw[2..6].copy_from_slice(&12u32.to_be_bytes());
        raw[6..14].copy_from_slice(&10_000u64.to_be_bytes());
        raw[14..22].copy_from_slice(&12_000u64.to_be_bytes());
        raw[22..26].copy_from_slice(&3_000u32.to_be_bytes());
        let frame = DiagnosticFrame::parse(&raw).unwrap();
        assert_eq!(frame.len, 480);
        assert_eq!(frame.seq, 12);
        assert_eq!(frame.arrival_bounds_us(11_000), (-1000, 2000));
        assert!(DiagnosticFrame::parse(&raw[..22]).is_none());
        raw[1] |= 1;
        assert!(DiagnosticFrame::parse(&raw).is_none());
    }

    #[test]
    fn denies_wrong_pairing_code() {
        assert_eq!(
            parse_handshake("PKARAOKE/1 000000 48000\n", "123456"),
            Err(HandshakeError::Authentication)
        );
    }

    #[test]
    fn rejects_unbounded_or_malformed_rate() {
        assert_eq!(
            parse_handshake("PKARAOKE/1 123456 0", "123456"),
            Err(HandshakeError::Format)
        );
        assert_eq!(
            parse_handshake("PKARAOKE/1 123456 999999", "123456"),
            Err(HandshakeError::Format)
        );
        assert_eq!(
            parse_handshake("PKARAOKE/1 123456 48000 extraneous", "123456"),
            Err(HandshakeError::Format)
        );
        assert_eq!(
            parse_handshake("GET / HTTP/1.1", "123456"),
            Err(HandshakeError::Format)
        );
    }
}
