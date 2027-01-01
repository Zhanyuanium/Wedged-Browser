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
    let mut candidate: PwaManifestCandidate =
        parse_manifest("https://Example.org:443/app", r#"{"name":"App"}"#)
            .unwrap()
            .into();
    candidate.icon_png_bytes = Some(png(16, 16, [255; 4]));
    let info = prepare_pwa_install(&candidate, tmp.path()).unwrap();
    assert_eq!(info.id, hash12("https://example.org/app"));
    assert_eq!(info.aumid, format!("app.doubao.wedged.pwa.{}", info.id));
    validate_frames(&fs::read(info.icon_path).unwrap());
}

fn png(width: u32, height: u32, color: [u8; 4]) -> Vec<u8> {
    let mut data = io::Cursor::new(vec![]);
    RgbaImage::from_pixel(width, height, Rgba(color))
        .write_to(&mut data, ImageFormat::Png)
        .unwrap();
    data.into_inner()
}

fn data_uri(bytes: &[u8]) -> String {
    use base64::{Engine, engine::general_purpose::STANDARD};
    format!("data:image/png;base64,{}", STANDARD.encode(bytes))
}

#[test]
fn favicon_safe_decode_and_disk_cache() {
    use favicon::*;
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let page = "https://Example.org:443/a";
    let src = data_uri(&png(512, 256, [15, 33, 48, 255]));
    let result = resolve(
        page,
        &[
            "file:///foo".into(),
            "data:image/svg+xml,%3Csvg/%3E".into(),
            src.clone(),
        ],
        root,
    )
    .unwrap();
    assert!(result.ok);
    assert_eq!(result.source_url, Some(src));
    assert_eq!((result.width, result.height), (256, 128));
    let path = result.path.unwrap();
    assert_eq!(
        path,
        get_cached("https://example.org/b", root)
            .unwrap()
            .path
            .unwrap()
    );
    assert_eq!(path, resolve(page, &[], root).unwrap().path.unwrap());
    assert!(!get_cached("http://example.org", root).unwrap().ok);
    assert!(!get_cached("https://example.org:444", root).unwrap().ok);
    assert!(get_cached("file:///foo", root).is_err());
    for bad in [
        b"<svg/>".to_vec(),
        vec![0; (2 << 20) + 1],
        png(2049, 2, [0; 4]),
        vec![0, 0, 1, 0, 255, 255],
    ] {
        assert!(!cache_bytes(page, &bad, None, root).unwrap().ok);
    }
    assert_eq!(
        image::open(&path).unwrap().into_rgba8().get_pixel(0, 0).0,
        [15, 33, 48, 255]
    );
    let replacement = cache_bytes(page, &png(1, 1, [255; 4]), None, root).unwrap();
    assert_eq!(replacement.path, Some(path));
    assert_eq!(get_cached(page, root).unwrap().width, 1);
}

#[test]
fn accepts_raster_formats_and_rgb_png_inside_ico() {
    let image = image::RgbImage::from_pixel(32, 32, image::Rgb([10, 40, 70]));
    for format in [
        ImageFormat::Png,
        ImageFormat::Jpeg,
        ImageFormat::WebP,
        ImageFormat::Gif,
        ImageFormat::Bmp,
    ] {
        let mut data = io::Cursor::new(vec![]);
        image.write_to(&mut data, format).unwrap();
        assert_eq!(
            icon::decode(data.get_ref()).unwrap().dimensions(),
            (32, 32),
            "{format:?}"
        );
    }
    use image::codecs::ico::{IcoEncoder, IcoFrame};
    let frame = IcoFrame::as_png(&image, 32, 32, image::ExtendedColorType::Rgb8).unwrap();
    let mut ico = vec![];
    IcoEncoder::new(&mut ico).encode_images(&[frame]).unwrap();
    assert_eq!(
        icon::decode(&ico).unwrap().get_pixel(0, 0).0,
        [10, 40, 70, 255]
    );
}

#[test]
fn ico_prioritizes_resolution_over_depth() {
    let mut ico = synthesize_ico(Some(&png(32, 32, [255; 4])), "Test", None).unwrap();
    // The 256px frame advertises a lower bit depth than its thumbnails.
    ico[6 + 3 * 16 + 6] = 24;
    let dir = tempfile::tempdir().unwrap();
    let result = favicon::cache_bytes("https://example.org", &ico, None, dir.path()).unwrap();
    assert_eq!((result.width, result.height), (256, 256));
}

fn serve_icon(body: Vec<u8>) -> (String, std::thread::JoinHandle<()>) {
    use std::{
        io::{Read, Write},
        net::TcpListener,
    };
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let origin = format!("http://{}", listener.local_addr().unwrap());
    let handle = std::thread::spawn(move || {
        let (mut stream, _) = listener.accept().unwrap();
        let mut request = [0; 1024];
        let size = stream.read(&mut request).unwrap();
        assert!(request[..size].starts_with(b"GET /favicon.ico "));
        write!(
            stream,
            "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
            body.len()
        )
        .unwrap();
        stream.write_all(&body).unwrap();
    });
    (origin, handle)
}

#[test]
fn http_origin_fallback_and_negative_cache() {
    let dir = tempfile::tempdir().unwrap();
    let (origin, handle) = serve_icon(png(48, 48, [255; 4]));
    let result = favicon::resolve(&format!("{origin}/app/page?query"), &[], dir.path()).unwrap();
    handle.join().unwrap();
    assert_eq!(result.source_url, Some(format!("{origin}/favicon.ico")));
    assert_eq!(result.width, 48);

    let (origin, handle) = serve_icon(b"not an image".to_vec());
    assert!(!favicon::resolve(&origin, &[], dir.path()).unwrap().ok);
    handle.join().unwrap();
    let miss = fs::read_dir(dir.path())
        .unwrap()
        .flatten()
        .map(|e| e.path())
        .find(|p| p.extension().unwrap() == "miss")
        .unwrap();
    let timestamp = fs::metadata(&miss).unwrap().modified().unwrap();
    assert!(!favicon::resolve(&origin, &[], dir.path()).unwrap().ok);
    assert_eq!(fs::metadata(&miss).unwrap().modified().unwrap(), timestamp);
    assert!(
        favicon::cache_bytes(&origin, &png(1, 1, [255; 4]), None, dir.path())
            .unwrap()
            .ok
    );
    assert!(!miss.exists());
}

#[test]
fn pwa_prefers_inline_then_manifest_then_cache_then_origin() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path();
    let colors = [
        [255, 0, 0, 255],
        [0, 255, 0, 255],
        [0, 0, 255, 255],
        [255, 255, 0, 255],
    ];
    let (origin, handle) = serve_icon(png(48, 48, colors[3]));
    let mut candidate: PwaManifestCandidate = serde_json::from_value(serde_json::json!({
        "name":"App","scope":"/","startUrl":format!("{origin}/app"),
        "faviconCacheDir":root,
        "icons":[{"src":data_uri(&png(16,16,colors[0])),"sizes":"16x16"},
                 {"src":data_uri(&png(64,64,colors[1])),"sizes":"64x64"}]
    }))
    .unwrap();
    let cached = favicon::cache_bytes(&origin, &png(32, 32, colors[2]), None, root).unwrap();
    let check = |c: &PwaManifestCandidate, platform, color| {
        let app = prepare_pwa_install_for_platform(c, root, platform).unwrap();
        let path = if platform == Platform::MacOs {
            root.join(format!("{}.macos.png", app.id))
        } else {
            app.icon_path.into()
        };
        let image = image::open(path).unwrap().into_rgba8();
        assert_eq!(
            image.get_pixel(image.width() / 2, image.height() / 2).0,
            color
        );
    };
    candidate.icon_png_bytes = Some(png(8, 8, colors[0]));
    check(&candidate, Platform::Windows, colors[0]);
    candidate.icon_png_bytes = None;
    check(&candidate, Platform::Android, colors[1]);
    candidate.icons.clear();
    candidate.icon_urls = vec!["data:image/png;base64,xxx".into()];
    check(&candidate, Platform::Ios, colors[2]);
    fs::remove_file(cached.path.unwrap()).unwrap();
    check(&candidate, Platform::MacOs, colors[3]);
    handle.join().unwrap();
}
