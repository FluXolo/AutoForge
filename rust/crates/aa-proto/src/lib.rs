//! Android Auto protocol framing, protobuf codec, TLSv1.2 channel, service discovery,
//! night mode solar calculation, diagnostic probes, and AA receiver session state machine.

pub mod framing;
pub mod identity;
pub mod night_mode;
pub mod probes;
pub mod protobuf;
pub mod relay;
pub mod service_discovery;
pub mod session;
pub mod tls_channel;
pub mod wireless_rfcomm;

pub use framing::AaFraming;
pub use identity::{AaIdentity, IdentityError};
pub use night_mode::{
    evaluate_auto_brightness, is_night, solar_altitude_deg, AutoBrightnessDecision,
};
pub use protobuf::{ProtoError, ProtobufField, ProtobufWriter};
pub use relay::{
    client_handshake, discover_relay_host, discover_relay_host_with_tcp_port, format_host_reply,
    parse_host_reply, pin_digest, pin_digest_hex, run_reverse_client,
    run_reverse_client_with_needs_aa, RelayError, RelayHost, RelayHostCallbacks, RelayHostInfo,
    ReverseBridgeCallbacks, ReverseRelayBridge, DISCOVER_REQ, HOST_PREFIX, RELAY_MAGIC,
    RELAY_PROBE_MAGIC, RELAY_TCP_PORT, RELAY_UDP_PORT, REVERSE_MAGIC, REVERSE_RELAY_PORT,
};
pub use service_discovery::{
    AaResolution, AaServiceDiscovery, ResolveConfigInput, ServiceDiscoveryConfig,
};
pub use session::{AaSession, AaSessionCallbacks, AaSessionConfig, TouchPointer};
pub use tls_channel::{AaMessage, AaTlsChannel, TlsChannelError};
pub use wireless_rfcomm::{
    build_wifi_info_response, build_wifi_start_request, build_wifi_start_response,
    build_wifi_version_request, decode_rfcomm_frame, encode_rfcomm_frame,
    handle_phone_rfcomm_message, RfcommStepResult, WirelessAaAcceptor, WirelessAaAcceptorCallbacks,
    WirelessDongleProfile, WIRELESS_AA_BT_UUID, WIRELESS_AA_TCP_PORT,
};
