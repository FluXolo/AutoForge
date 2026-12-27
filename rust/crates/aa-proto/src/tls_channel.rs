//! Encrypted/plaintext AA framing & message reassembly over `rustls::ClientConnection`.

use std::io::{self, Cursor, Read, Write};
use std::sync::Mutex;

use rustls::{ClientConnection, Error as RustlsError};
use thiserror::Error;

use crate::framing::AaFraming;
use crate::service_discovery::AaServiceDiscovery;

#[derive(Debug, Error)]
pub enum TlsChannelError {
    #[error("I/O error: {0}")]
    Io(#[from] io::Error),
    #[error("TLS error: {0}")]
    Tls(#[from] RustlsError),
    #[error("message did not terminate after {0} frames")]
    TooManyFrames(usize),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AaMessage {
    pub channel_id: u8,
    pub message_type: u8,
    pub payload: Vec<u8>,
    pub frames: usize,
}

struct TlsIoState<W: Write + Send> {
    conn: ClientConnection,
    writer: W,
    pending: Vec<u8>,
}

/// Thread-safe Android Auto channel over TLS:
/// reads/writes AA frames with plaintext headers and TLS-wrapped payloads.
pub struct AaTlsChannel<R: Read + Send, W: Write + Send> {
    reader: Mutex<R>,
    state: Mutex<TlsIoState<W>>,
}

impl<R: Read + Send, W: Write + Send> AaTlsChannel<R, W> {
    pub fn new(conn: ClientConnection, reader: R, writer: W, initial_pending: Vec<u8>) -> Self {
        Self {
            reader: Mutex::new(reader),
            state: Mutex::new(TlsIoState {
                conn,
                writer,
                pending: initial_pending,
            }),
        }
    }

    pub fn send_control_encrypted(
        &self,
        message_id: u16,
        body: &[u8],
        log: &dyn Fn(&str),
    ) -> Result<(), TlsChannelError> {
        self.send_encrypted(
            AaFraming::CHANNEL_CONTROL,
            AaFraming::MESSAGE_SPECIFIC,
            message_id,
            body,
            log,
        )
    }

    pub fn send_channel_control(
        &self,
        channel_id: u8,
        message_id: u16,
        body: &[u8],
        log: &dyn Fn(&str),
    ) -> Result<(), TlsChannelError> {
        self.send_encrypted(
            channel_id,
            AaFraming::MESSAGE_CONTROL,
            message_id,
            body,
            log,
        )
    }

    pub fn send_channel_specific(
        &self,
        channel_id: u8,
        message_id: u16,
        body: &[u8],
        log: &dyn Fn(&str),
    ) -> Result<(), TlsChannelError> {
        self.send_encrypted(
            channel_id,
            AaFraming::MESSAGE_SPECIFIC,
            message_id,
            body,
            log,
        )
    }

    pub fn send_control_plain(
        &self,
        message_id: u16,
        body: &[u8],
        log: &dyn Fn(&str),
    ) -> Result<(), TlsChannelError> {
        let frame = AaFraming::control_message(message_id, body, AaFraming::ENCRYPTION_PLAIN);
        log(&format!(
            "TX {} plain {}B",
            AaFraming::control_message_name(message_id as i32),
            frame.len()
        ));
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.writer.write_all(&frame)?;
        guard.writer.flush()?;
        Ok(())
    }

    fn send_encrypted(
        &self,
        channel_id: u8,
        message_type: u8,
        message_id: u16,
        body: &[u8],
        log: &dyn Fn(&str),
    ) -> Result<(), TlsChannelError> {
        let mut plain = Vec::with_capacity(2 + body.len());
        plain.extend_from_slice(&message_id.to_be_bytes());
        plain.extend_from_slice(body);

        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.conn.writer().write_all(&plain)?;
        guard.conn.writer().flush()?;
        let mut cipher = Vec::new();
        while guard.conn.wants_write() {
            guard.conn.write_tls(&mut cipher)?;
        }

        let frame = AaFraming::frame(
            channel_id,
            AaFraming::FRAME_BULK,
            AaFraming::ENCRYPTION_ENCRYPTED,
            message_type,
            &cipher,
            None,
        );
        let noisy_tx = message_id == AaFraming::MSG_AV_MEDIA_ACK
            || message_id == AaFraming::MSG_PING_REQUEST
            || message_id == AaFraming::MSG_PING_RESPONSE
            || (channel_id as i32 == AaServiceDiscovery::CHANNEL_SENSOR
                && message_id == AaFraming::MSG_SENSOR_EVENT);
        if !noisy_tx {
            log(&format!(
                "TX {} on {} encrypted plain={}B cipher={}B",
                AaFraming::control_message_name(message_id as i32),
                AaFraming::channel_name(channel_id),
                plain.len(),
                cipher.len()
            ));
        }
        guard.writer.write_all(&frame)?;
        guard.writer.flush()?;
        Ok(())
    }

    pub fn receive_message(&self, _log: &dyn Fn(&str)) -> Result<AaMessage, TlsChannelError> {
        let mut channel_id: Option<u8> = None;
        let mut message_type: u8 = AaFraming::MESSAGE_SPECIFIC;
        let mut frames = 0usize;
        let mut acc = Vec::new();

        loop {
            let frame = {
                let mut reader = self.reader.lock().unwrap_or_else(|e| e.into_inner());
                AaFraming::read_frame(&mut *reader)?
            };
            frames += 1;
            if channel_id.is_none() {
                channel_id = Some(frame.channel_id);
                message_type = frame.message_type;
            }

            let plain = if frame.encryption == AaFraming::ENCRYPTION_ENCRYPTED {
                self.unwrap_record(&frame.payload)?
            } else {
                frame.payload.clone()
            };
            acc.extend_from_slice(&plain);

            if frame.channel_id as i32 == AaFraming::CHANNEL_CONTROL as i32 {
                // Only log control frames here when caller passes a verbose logger;
                // high-level decoded control messages are logged cleanly in AaSession.
                let _ = &plain;
            }

            if frame.is_last() {
                break;
            }
            if frames > 512 {
                return Err(TlsChannelError::TooManyFrames(frames));
            }
        }

        Ok(AaMessage {
            channel_id: channel_id.unwrap_or(0),
            message_type,
            payload: acc,
            frames,
        })
    }

    fn unwrap_record(&self, record: &[u8]) -> Result<Vec<u8>, TlsChannelError> {
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.pending.extend_from_slice(record);
        let mut out = Vec::new();
        while !guard.pending.is_empty() {
            let state = &mut *guard;
            let n = {
                let mut cursor = Cursor::new(&state.pending[..]);
                state.conn.read_tls(&mut cursor)?
            };
            if n > 0 {
                state.pending.drain(..n);
            }
            let io_state = state.conn.process_new_packets()?;
            let to_read = io_state.plaintext_bytes_to_read();
            if to_read > 0 {
                let mut buf = vec![0u8; to_read];
                let mut total = 0;
                while total < to_read {
                    match guard.conn.reader().read(&mut buf[total..]) {
                        Ok(0) => break,
                        Ok(read_n) => total += read_n,
                        Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                        Err(e) => return Err(TlsChannelError::Io(e)),
                    }
                }
                out.extend_from_slice(&buf[..total]);
            }
            if n == 0 {
                break;
            }
        }
        Ok(out)
    }
}
