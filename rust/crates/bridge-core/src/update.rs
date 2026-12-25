//! Update checker JSON parsing and tag check (`UpdateChecker.kt`).

use serde::{Deserialize, Serialize};
use serde_json::Value;

pub const DEFAULT_REPO: &str = "FluXolo/AutoForge";

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ReleaseInfo {
    pub tag_name: String,
    pub version: String,
    pub title: String,
    pub html_url: String,
    pub apk_url: Option<String>,
}

pub fn is_allowed_release_page_url(url: &str) -> bool {
    url.starts_with("https://github.com/FluXolo/AutoForge/releases/")
        || url.starts_with("https://github.com/FluXolo/AA-Bridge-Rust/releases/")
}

pub fn is_allowed_apk_url(url: &str) -> bool {
    url.starts_with("https://github.com/FluXolo/AutoForge/releases/download/")
        || url.starts_with("https://github.com/FluXolo/AA-Bridge-Rust/releases/download/")
}

pub fn parse_latest_release_json(
    body: &str,
    current_version: &str,
) -> Result<Option<ReleaseInfo>, String> {
    let val: Value = serde_json::from_str(body).map_err(|e| format!("invalid JSON: {e}"))?;
    let tag_raw = val
        .get("tag_name")
        .and_then(|v| v.as_str())
        .ok_or_else(|| "missing tag_name".to_string())?;
    let version = tag_raw.strip_prefix('v').unwrap_or(tag_raw).to_string();
    if !is_update_available(&version, current_version) {
        return Ok(None);
    }
    let html_url = val
        .get("html_url")
        .and_then(|v| v.as_str())
        .ok_or_else(|| "missing html_url".to_string())?
        .to_string();
    if !is_allowed_release_page_url(&html_url) {
        return Err("untrusted release html_url".to_string());
    }
    let apk_url = val
        .get("assets")
        .and_then(|v| v.as_array())
        .and_then(|assets| {
            let mut fallback: Option<String> = None;
            for asset in assets {
                let Some(name) = asset.get("name").and_then(|v| v.as_str()) else {
                    continue;
                };
                if !name.ends_with(".apk") {
                    continue;
                }
                let Some(url) = asset
                    .get("browser_download_url")
                    .and_then(|v| v.as_str())
                    .filter(|u| is_allowed_apk_url(u))
                else {
                    continue;
                };
                if name.to_ascii_lowercase().contains("universal") {
                    return Some(url.to_string());
                }
                if fallback.is_none() {
                    fallback = Some(url.to_string());
                }
            }
            fallback
        });
    Ok(Some(ReleaseInfo {
        tag_name: tag_raw.to_string(),
        title: format!("Update available: v{version}"),
        version,
        html_url,
        apk_url,
    }))
}

pub fn is_update_available(latest_tag_without_v: &str, current_version: &str) -> bool {
    latest_tag_without_v != current_version
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_newer_release_and_picks_apk_asset() {
        let body = r#"{
            "tag_name": "v1.4.0",
            "html_url": "https://github.com/FluXolo/AA-Bridge-Rust/releases/tag/v1.4.0",
            "assets": [
                {"name": "notes.txt", "browser_download_url": "https://github.com/FluXolo/AA-Bridge-Rust/releases/download/v1.4.0/notes.txt"},
                {"name": "AA-Bridge-Rust-v1.4.0.apk", "browser_download_url": "https://github.com/FluXolo/AA-Bridge-Rust/releases/download/v1.4.0/AA-Bridge-Rust-v1.4.0.apk"}
            ]
        }"#;
        let info = parse_latest_release_json(body, "1.3.1").unwrap().unwrap();
        assert_eq!("Update available: v1.4.0", info.title);
        assert_eq!(
            Some(
                "https://github.com/FluXolo/AA-Bridge-Rust/releases/download/v1.4.0/AA-Bridge-Rust-v1.4.0.apk"
                    .to_string()
            ),
            info.apk_url
        );
        assert!(parse_latest_release_json(body, "1.4.0").unwrap().is_none());
    }

    #[test]
    fn prefers_universal_apk_when_multiple_abi_apks_exist() {
        let body = r#"{
            "tag_name": "v2.0.0",
            "html_url": "https://github.com/FluXolo/AA-Bridge-Rust/releases/tag/v2.0.0",
            "assets": [
                {"name": "AA-Bridge-Rust-v2.0.0-arm64-v8a.apk", "browser_download_url": "https://github.com/FluXolo/AA-Bridge-Rust/releases/download/v2.0.0/AA-Bridge-Rust-v2.0.0-arm64-v8a.apk"},
                {"name": "AA-Bridge-Rust-v2.0.0-universal.apk", "browser_download_url": "https://github.com/FluXolo/AA-Bridge-Rust/releases/download/v2.0.0/AA-Bridge-Rust-v2.0.0-universal.apk"},
                {"name": "AA-Bridge-Rust-v2.0.0-x86_64.apk", "browser_download_url": "https://github.com/FluXolo/AA-Bridge-Rust/releases/download/v2.0.0/AA-Bridge-Rust-v2.0.0-x86_64.apk"}
            ]
        }"#;
        let info = parse_latest_release_json(body, "1.3.1").unwrap().unwrap();
        assert_eq!(
            Some(
                "https://github.com/FluXolo/AA-Bridge-Rust/releases/download/v2.0.0/AA-Bridge-Rust-v2.0.0-universal.apk"
                    .to_string()
            ),
            info.apk_url
        );
    }

    #[test]
    fn allows_autoforge_and_transitional_urls() {
        let body = r#"{
            "tag_name": "v3.0.0",
            "html_url": "https://github.com/FluXolo/AutoForge/releases/tag/v3.0.0",
            "assets": [
                {"name": "AutoForge-v3.0.0-arm64-v8a.apk", "browser_download_url": "https://github.com/FluXolo/AutoForge/releases/download/v3.0.0/AutoForge-v3.0.0-arm64-v8a.apk"},
                {"name": "AutoForge-v3.0.0-universal.apk", "browser_download_url": "https://github.com/FluXolo/AutoForge/releases/download/v3.0.0/AutoForge-v3.0.0-universal.apk"}
            ]
        }"#;
        let info = parse_latest_release_json(body, "2.3.0").unwrap().unwrap();
        assert_eq!(
            Some(
                "https://github.com/FluXolo/AutoForge/releases/download/v3.0.0/AutoForge-v3.0.0-universal.apk"
                    .to_string()
            ),
            info.apk_url
        );
    }

    #[test]
    fn rejects_non_github_other_repos_or_cleartext_urls() {
        let untrusted_html = r#"{"tag_name":"v1.4.0","html_url":"http://evil.com/r","assets":[]}"#;
        assert!(parse_latest_release_json(untrusted_html, "1.3.1").is_err());

        let other_repo_html = r#"{"tag_name":"v2.1.0","html_url":"https://github.com/other/repo/releases/tag/v2.1.0","assets":[]}"#;
        assert!(parse_latest_release_json(other_repo_html, "1.3.1").is_err());

        let untrusted_apk = r#"{
            "tag_name":"v1.4.0",
            "html_url":"https://github.com/FluXolo/AA-Bridge-Rust/releases/tag/v1.4.0",
            "assets":[
                {"name":"bad.apk","browser_download_url":"https://evil.com/bad.apk"},
                {"name":"other.apk","browser_download_url":"https://github.com/other/repo/releases/download/v2.1.0/bad.apk"}
            ]
        }"#;
        let info = parse_latest_release_json(untrusted_apk, "1.3.1")
            .unwrap()
            .unwrap();
        assert_eq!(None, info.apk_url);
    }
}
