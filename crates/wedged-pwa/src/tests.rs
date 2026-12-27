use super::*;
use image::{ImageFormat, Rgba, RgbaImage};

#[test]
fn folder_hash_is_canonical_and_isolated_and_entry_is_encoded() {
    let tmp = tempfile::tempdir().unwrap();
    let a = tmp.path().join("Project A");
    let b = tmp.path().join("Project B");
    fs::create_dir_all(a.join("pages")).unwrap();
    fs::create_dir(&b).unwrap();
    fs::write(a.join("pages/Hi #1.html"), "hello").unwrap();
    let info = compute_local_project(&a, r"pages\Hi #1.html").unwrap();
    assert_eq!(
        info,
        compute_local_project(a.join("pages/.."), "pages/Hi #1.html").unwrap()
    );
    assert_eq!(info.display_name, "Project A");
    assert_eq!(
        info.folder_hash,
        format!("{:x}", Sha256::digest(info.folder_path.to_lowercase()))[..12]
    );
    assert_eq!(
        info.virtual_host,
        format!("{}.local.wedged.invalid", info.folder_hash)
    );
    assert_eq!(
        info.entry_url,
        format!("https://{}/pages/Hi%20%231.html", info.virtual_host)
    );
    assert_ne!(
        info.virtual_host,
        compute_local_project(b, "index.html").unwrap().virtual_host
    );
    for bad in [
        "",
        "../outside",
        "/root",
        "file:///example",
        r"C:\path",
        r"pages\..\bad.html",
    ] {
        assert!(compute_local_project(&a, bad).is_err(), "{bad}");
    }
}

#[test]
fn manifest_resolves_relative_urls_and_selects_largest_png() {
    let m = parse_manifest(
        "https://Example.org/app/index.html",
        r##"{
        "name":" Project Editor ","short_name":"Edit","start_url":"./open?item=a",
        "scope":"./","theme_color":"#7354ef","icons":[
            {"src":"old.png","sizes":"16x16 32x32"},
            {"src":"../img/icon.png","type":"image/png","sizes":"512x512","purpose":"any maskable"},
            {"src":"javascript:alert(0)"},{}
        ]}"##,
    )
    .unwrap();
    assert_eq!(m.name, "Project Editor");
    assert_eq!(m.short_name.as_deref(), Some("Edit"));
    assert_eq!(m.start_url, "https://example.org/app/open?item=a");
    assert_eq!(m.scope, "https://example.org/app/");
    assert_eq!(m.theme_color.as_deref(), Some("#7354ef"));
    assert_eq!(m.icons.len(), 2);
    assert_eq!(m.icons[0].src, "https://example.org/app/old.png");
    let candidate = PwaManifestCandidate::from(m);
    assert_eq!(
        candidate.icon_url.as_deref(),
        Some("https://example.org/img/icon.png")
    );
}

#[test]
fn manifest_defaults_do_not_change_origin() {
    let page = "https://app.example/notes/current?from=launch";
    let m = parse_manifest(
        page,
        r#"{"short_name":"Notes","start_url":"https://bad.example","scope":"/other"}"#,
    )
    .unwrap();
    assert_eq!(m.name, "Notes");
    assert_eq!(m.start_url, page);
    assert_eq!(m.scope, "https://app.example/notes/");
    assert!(parse_manifest("file:///bad", "{}").is_err());
    assert!(parse_manifest(page, "[]").is_err());
}

fn validate_frames(data: &[u8]) -> Vec<RgbaImage> {
    assert_eq!(&data[..6], &[0, 0, 1, 0, 4, 0]);
    let mut offset = 6 + 4 * 16;
    let mut frames = Vec::new();
    for (i, size) in [16u32, 32, 48, 256].into_iter().enumerate() {
        let dir = &data[6 + i * 16..][..16];
        assert_eq!(&dir[..8], &[size as u8, size as u8, 0, 0, 1, 0, 32, 0]);
        let len = u32::from_le_bytes(dir[8..12].try_into().unwrap()) as usize;
        assert_eq!(
            u32::from_le_bytes(dir[12..16].try_into().unwrap()) as usize,
            offset
        );
        let png = &data[offset..offset + len];
        assert_eq!(&png[..8], b"\x89PNG\r\n\x1a\n");
        let image = image::load_from_memory_with_format(png, ImageFormat::Png)
            .unwrap()
            .into_rgba8();
        assert_eq!(image.dimensions(), (size, size));
        frames.push(image);
        offset += len;
    }
    assert_eq!(data.len(), offset);
    frames
}

#[test]
fn png_to_ico_preserves_pixels_and_aspect_ratio() {
    let color = Rgba([15, 53, 220, 255]);
    let image = RgbaImage::from_pixel(64, 32, color);
    let mut bytes = io::Cursor::new(Vec::new());
    image.write_to(&mut bytes, ImageFormat::Png).unwrap();
    let ico = synthesize_ico(Some(bytes.get_ref()), "X", None).unwrap();
    for frame in validate_frames(&ico) {
        let half = frame.width() / 2;
        assert_eq!(*frame.get_pixel(half, half), color);
        assert_eq!(frame.get_pixel(half, 0)[3], 0);
    }
    assert!(synthesize_ico(Some(b"bad png"), "X", None).is_err());
}

#[test]
fn fallback_icon_has_gradient_transparency_and_distinct_monogram() {
    let ico = synthesize_ico(None, "Atlas", Some("#2244aa")).unwrap();
    let frames = validate_frames(&ico);
    let large = frames.last().unwrap();
    assert_eq!(large.get_pixel(0, 0)[3], 0);
    assert_ne!(large.get_pixel(48, 48), large.get_pixel(210, 210));
    assert!(large.pixels().any(|p| p.0 == [255; 4]));
    assert_ne!(ico, synthesize_ico(None, "Beta", Some("#2244aa")).unwrap());
    assert_ne!(ico, synthesize_ico(None, "Atlas", Some("red")).unwrap());
}

#[test]
fn candidate_json_uses_winui_byte_array_encoding() {
    let input = serde_json::json!({
        "name":"App","startUrl":"https://example.org/app","scope":"https://example.org/",
        "iconUrl":null,"themeColor":null,"iconPngBytes":"iVBORw0KGgo="
    });
    let candidate: PwaManifestCandidate = serde_json::from_value(input.clone()).unwrap();
    assert_eq!(
        candidate.icon_png_bytes.as_deref(),
        Some(b"\x89PNG\r\n\x1a\n".as_slice())
    );
    assert_eq!(serde_json::to_value(candidate).unwrap(), input);
}

#[test]
fn prepares_install_with_normalized_id_and_aumid() {
    let tmp = tempfile::tempdir().unwrap();
    let candidate = parse_manifest("https://Example.org:443/app", r#"{"name":"App"}"#)
        .unwrap()
        .into();
    let info = prepare_pwa_install(&candidate, tmp.path()).unwrap();
    assert_eq!(info.id, hash12("https://example.org/app"));
    assert_eq!(info.aumid, format!("app.doubao.wedged.pwa.{}", info.id));
    validate_frames(&fs::read(info.icon_path).unwrap());
}
