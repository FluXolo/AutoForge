//! Pure Rust `uiautomator dump` parser and guardrails for Shizuku AA head-unit auto-start.

use serde::Serialize;

pub const AA_PACKAGE: &str = "com.google.android.projection.gearhead";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UiNode {
    pub text: String,
    pub desc: String,
    pub pkg: String,
    pub clickable: bool,
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

impl UiNode {
    pub fn center_x(&self) -> i32 {
        (self.left + self.right) / 2
    }

    pub fn center_y(&self) -> i32 {
        (self.top + self.bottom) / 2
    }

    pub fn label(&self) -> String {
        format!("{} {}", self.text, self.desc).trim().to_string()
    }

    pub fn where_str(&self) -> String {
        let lbl: String = self.label().chars().take(40).collect();
        format!(
            "'{lbl}' [{},{}][{},{}]",
            self.left, self.top, self.right, self.bottom
        )
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HeadUnitUiDecision {
    pub aa_in_front: bool,
    pub node_count: usize,
    pub action: String,
    pub tap_x: i32,
    pub tap_y: i32,
    pub tap_where: String,
    pub seen_packages: Vec<String>,
    pub aa_labels: Vec<String>,
}

pub fn valid_point(x: i32, y: i32) -> bool {
    (0..=20_000).contains(&x) && (0..=20_000).contains(&y)
}

fn unescape_xml(s: &str) -> String {
    s.replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
}

fn extract_attr(tag: &str, name: &str) -> String {
    let bytes = tag.as_bytes();
    let needle = format!("{name}=\"");
    let n_bytes = needle.as_bytes();
    let mut i = 0;
    while i + n_bytes.len() <= bytes.len() {
        let prev_ws = i > 0 && bytes[i - 1].is_ascii_whitespace();
        if prev_ws && &bytes[i..i + n_bytes.len()] == n_bytes {
            let start = i + n_bytes.len();
            if let Some(end_rel) = bytes[start..].iter().position(|&b| b == b'"') {
                return unescape_xml(&tag[start..start + end_rel]);
            }
            return String::new();
        }
        i += 1;
    }
    String::new()
}

fn parse_bounds(bounds: &str) -> Option<(i32, i32, i32, i32)> {
    let rest = bounds.strip_prefix('[')?;
    let (l_str, rest) = rest.split_once(',')?;
    let (t_str, rest) = rest.split_once("][")?;
    let (r_str, rest) = rest.split_once(',')?;
    let b_str = rest.strip_suffix(']')?;
    let ok_num = |s: &str| !s.is_empty() && s.len() <= 5 && s.bytes().all(|b| b.is_ascii_digit());
    if !ok_num(l_str) || !ok_num(t_str) || !ok_num(r_str) || !ok_num(b_str) {
        return None;
    }
    let l: i32 = l_str.parse().ok()?;
    let t: i32 = t_str.parse().ok()?;
    let r: i32 = r_str.parse().ok()?;
    let b: i32 = b_str.parse().ok()?;
    if r <= l || b <= t {
        return None;
    }
    Some((l, t, r, b))
}

pub fn parse_nodes(xml: &str) -> Vec<UiNode> {
    let mut out = Vec::new();
    let mut rest = xml;
    while let Some(start) = rest.find("<node") {
        let after = &rest[start + 5..];
        let Some(first) = after.chars().next() else {
            break;
        };
        if !first.is_ascii_whitespace() && first != '>' && first != '/' {
            rest = after;
            continue;
        }
        let Some(end) = after.find('>') else {
            break;
        };
        let tag = &rest[start..start + 5 + end + 1];
        rest = &after[end + 1..];
        let bounds = extract_attr(tag, "bounds");
        let Some((left, top, right, bottom)) = parse_bounds(&bounds) else {
            continue;
        };
        out.push(UiNode {
            text: extract_attr(tag, "text"),
            desc: extract_attr(tag, "content-desc"),
            pkg: extract_attr(tag, "package"),
            clickable: extract_attr(tag, "clickable") == "true",
            left,
            top,
            right,
            bottom,
        });
    }
    out
}

pub fn only_aa(nodes: &[UiNode]) -> Vec<&UiNode> {
    nodes.iter().filter(|n| n.pkg == AA_PACKAGE).collect()
}

pub fn aa_in_front(nodes: &[UiNode]) -> bool {
    let mut saw_aa = false;
    for n in nodes {
        if n.pkg.is_empty() || n.pkg == "com.android.systemui" {
            continue;
        }
        if n.pkg != AA_PACKAGE {
            return false;
        }
        saw_aa = true;
    }
    saw_aa
}

fn contains_head_unit_verb(label: &str, verb: &str) -> bool {
    let trimmed = label.trim();
    if trimmed.is_empty() {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    let words: Vec<&str> = lower.split_whitespace().collect();
    for i in 0..words.len() {
        if words[i] != verb {
            continue;
        }
        let rest = &words[i + 1..];
        if rest.len() >= 3 && rest[0] == "head" && rest[1] == "unit" && rest[2] == "server" {
            return true;
        }
        if rest.len() >= 2 && rest[0] == "headunit" && rest[1] == "server" {
            return true;
        }
    }
    // Multilingual Google Android Auto developer menu labels (Arabic, Italian, Spanish, French, German)
    if verb == "start" {
        trimmed.contains("بدء خادم")
            || trimmed.contains("تشغيل خادم")
            || lower.contains("avvia server")
            || lower.contains("iniciar servidor")
            || lower.contains("démarrer le serveur")
            || lower.contains("headunit-server starten")
            || lower.contains("server der headunit starten")
    } else if verb == "stop" {
        trimmed.contains("إيقاف خادم")
            || trimmed.contains("ايقاف خادم")
            || lower.contains("interrompi server")
            || lower.contains("detener servidor")
            || lower.contains("arrêter le serveur")
            || lower.contains("headunit-server beenden")
            || lower.contains("headunit-server stoppen")
    } else {
        false
    }
}

fn matches_overflow_desc(desc: &str) -> bool {
    let trimmed = desc.trim();
    if trimmed.is_empty() {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    lower.contains("more options")
        || lower == "options"
        || lower.contains("altre opzioni")
        || lower.contains("más opciones")
        || lower.contains("plus d'options")
        || lower.contains("weitere optionen")
        || trimmed.contains("خيارات")
        || trimmed.contains("المزيد")
}

pub fn start_item(nodes: &[UiNode]) -> Option<&UiNode> {
    nodes
        .iter()
        .find(|n| n.pkg == AA_PACKAGE && contains_head_unit_verb(&n.label(), "start"))
}

pub fn stop_item(nodes: &[UiNode]) -> Option<&UiNode> {
    nodes
        .iter()
        .find(|n| n.pkg == AA_PACKAGE && contains_head_unit_verb(&n.label(), "stop"))
}

pub fn overflow_button(nodes: &[UiNode], guess_by_position: bool) -> Option<&UiNode> {
    if let Some(node) = nodes
        .iter()
        .find(|n| n.pkg == AA_PACKAGE && matches_overflow_desc(&n.desc))
    {
        return Some(node);
    }
    if !guess_by_position {
        return None;
    }
    let height = nodes.iter().map(|n| n.bottom).max()?;
    nodes
        .iter()
        .filter(|n| {
            n.pkg == AA_PACKAGE
                && n.clickable
                && n.bottom <= height / 5
                && n.text.is_empty()
                && n.desc.is_empty()
                && (n.right - n.left) * 2 <= (n.bottom - n.top) * 3
        })
        .max_by_key(|n| n.right)
}

fn is_aa_subscreen_or_dialog(aa_labels: &[String]) -> bool {
    aa_labels.iter().any(|l| {
        let lower = l.to_ascii_lowercase();
        lower == "developer settings"
            || lower == "application mode"
            || lower == "audio codec"
            || lower == "video resolution"
            || lower == "cancel"
            || lower == "clear all data"
            || lower == "force debug logging"
    })
}

pub fn inspect_head_unit_ui(xml: &str, guess_by_position: bool) -> HeadUnitUiDecision {
    let nodes = parse_nodes(xml);
    let in_front = aa_in_front(&nodes);
    let mut seen_packages = Vec::new();
    for n in &nodes {
        if !n.pkg.is_empty() && !seen_packages.contains(&n.pkg) {
            seen_packages.push(n.pkg.clone());
        }
    }
    let aa_labels: Vec<String> = nodes
        .iter()
        .filter(|n| n.pkg == AA_PACKAGE)
        .map(UiNode::label)
        .filter(|l| !l.is_empty())
        .take(15)
        .collect();

    if !in_front {
        return HeadUnitUiDecision {
            aa_in_front: false,
            node_count: nodes.len(),
            action: "none".to_string(),
            tap_x: 0,
            tap_y: 0,
            tap_where: String::new(),
            seen_packages,
            aa_labels,
        };
    }

    if stop_item(&nodes).is_some() {
        return HeadUnitUiDecision {
            aa_in_front: true,
            node_count: nodes.len(),
            action: "already_running".to_string(),
            tap_x: 0,
            tap_y: 0,
            tap_where: String::new(),
            seen_packages,
            aa_labels,
        };
    }

    if let Some(start) = start_item(&nodes) {
        let (x, y) = (start.center_x(), start.center_y());
        if valid_point(x, y) {
            return HeadUnitUiDecision {
                aa_in_front: true,
                node_count: nodes.len(),
                action: "tap_start".to_string(),
                tap_x: x,
                tap_y: y,
                tap_where: start.where_str(),
                seen_packages,
                aa_labels,
            };
        }
    }

    if let Some(ov) = overflow_button(&nodes, guess_by_position) {
        let (x, y) = (ov.center_x(), ov.center_y());
        if valid_point(x, y) {
            return HeadUnitUiDecision {
                aa_in_front: true,
                node_count: nodes.len(),
                action: "tap_overflow".to_string(),
                tap_x: x,
                tap_y: y,
                tap_where: ov.where_str(),
                seen_packages,
                aa_labels,
            };
        }
    }

    if is_aa_subscreen_or_dialog(&aa_labels) {
        return HeadUnitUiDecision {
            aa_in_front: true,
            node_count: nodes.len(),
            action: "press_back".to_string(),
            tap_x: 0,
            tap_y: 0,
            tap_where: String::new(),
            seen_packages,
            aa_labels,
        };
    }

    HeadUnitUiDecision {
        aa_in_front: true,
        node_count: nodes.len(),
        action: "none".to_string(),
        tap_x: 0,
        tap_y: 0,
        tap_where: String::new(),
        seen_packages,
        aa_labels,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_non_aa_foreground_apps() {
        let xml = r#"
        <hierarchy>
            <node text="Start head unit server" content-desc="" package="com.evil.app" clickable="true" bounds="[10,10][500,100]" />
            <node text="Android Auto" content-desc="" package="com.google.android.projection.gearhead" clickable="false" bounds="[0,0][1080,2400]" />
        </hierarchy>"#;
        let dec = inspect_head_unit_ui(xml, true);
        assert!(!dec.aa_in_front);
        assert_eq!("none", dec.action);
    }

    #[test]
    fn detects_start_item_and_stop_item() {
        let start_xml = r#"
        <hierarchy>
            <node text="" content-desc="" package="com.android.systemui" clickable="false" bounds="[0,0][1080,80]" />
            <node text="Start head unit server" content-desc="" package="com.google.android.projection.gearhead" clickable="true" bounds="[400,200][1000,300]" />
        </hierarchy>"#;
        let dec = inspect_head_unit_ui(start_xml, false);
        assert!(dec.aa_in_front);
        assert_eq!("tap_start", dec.action);
        assert_eq!((700, 250), (dec.tap_x, dec.tap_y));

        let stop_xml = start_xml.replace("Start head unit server", "Stop head unit server");
        let dec2 = inspect_head_unit_ui(&stop_xml, false);
        assert_eq!("already_running", dec2.action);
    }

    #[test]
    fn detects_overflow_by_desc_and_position_without_guessing_labelled_icons() {
        let desc_xml = r#"
        <hierarchy>
            <node text="" content-desc="More options" package="com.google.android.projection.gearhead" clickable="true" bounds="[960,100][1060,200]" />
        </hierarchy>"#;
        let d1 = inspect_head_unit_ui(desc_xml, false);
        assert_eq!("tap_overflow", d1.action);
        assert_eq!((1010, 150), (d1.tap_x, d1.tap_y));

        // Unlabelled icon in top 1/5th guessed only when guess_by_position = true; labelled icon skipped
        let pos_xml = r#"
        <hierarchy>
            <node text="" content-desc="Navigate up" package="com.google.android.projection.gearhead" clickable="true" bounds="[20,100][120,200]" />
            <node text="" content-desc="" package="com.google.android.projection.gearhead" clickable="true" bounds="[960,100][1060,200]" />
            <node text="Body" content-desc="" package="com.google.android.projection.gearhead" clickable="false" bounds="[0,200][1080,2400]" />
        </hierarchy>"#;
        let d2 = inspect_head_unit_ui(pos_xml, true);
        assert_eq!("tap_overflow", d2.action);
        assert_eq!((1010, 150), (d2.tap_x, d2.tap_y));

        let d3 = inspect_head_unit_ui(pos_xml, false);
        assert_eq!("none", d3.action);
    }

    #[test]
    fn rejects_invalid_or_out_of_range_bounds() {
        let bad_xml = r#"
        <hierarchy>
            <node text="Start head unit server" content-desc="" package="com.google.android.projection.gearhead" clickable="true" bounds="[500,200][400,300]" />
        </hierarchy>"#;
        let d = inspect_head_unit_ui(bad_xml, false);
        assert_eq!(0, d.node_count);
        assert!(!valid_point(-1, 10));
        assert!(!valid_point(20_001, 10));
        assert!(valid_point(1010, 150));
    }

    #[test]
    fn presses_back_on_developer_settings_subscreen() {
        let xml = r#"
        <hierarchy>
            <node text="Developer settings" content-desc="" package="com.google.android.projection.gearhead" clickable="false" bounds="[140,120][700,200]" />
            <node text="Application Mode" content-desc="" package="com.google.android.projection.gearhead" clickable="true" bounds="[40,260][1000,360]" />
            <node text="Audio Codec" content-desc="" package="com.google.android.projection.gearhead" clickable="true" bounds="[40,400][1000,500]" />
        </hierarchy>"#;
        let d = inspect_head_unit_ui(xml, false);
        assert!(d.aa_in_front);
        assert_eq!("press_back", d.action);
    }

    #[test]
    fn detects_arabic_and_localized_start_stop_labels() {
        let ar_start = r#"
        <hierarchy>
            <node text="بدء خادم وحدة الرأس" content-desc="" package="com.google.android.projection.gearhead" clickable="true" bounds="[100,400][800,500]" />
        </hierarchy>"#;
        let d1 = inspect_head_unit_ui(ar_start, false);
        assert!(d1.aa_in_front);
        assert_eq!("tap_start", d1.action);

        let ar_stop = ar_start.replace("بدء خادم وحدة الرأس", "إيقاف خادم وحدة الرأس");
        let d2 = inspect_head_unit_ui(&ar_stop, false);
        assert_eq!("already_running", d2.action);
    }
}
