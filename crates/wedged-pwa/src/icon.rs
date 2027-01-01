use crate::Result;
use image::{
    ExtendedColorType, ImageReader, Limits, Rgba, RgbaImage,
    codecs::ico::{IcoEncoder, IcoFrame},
    imageops::{self, FilterType},
};
use std::io::Cursor;
use tiny_skia::{
    Color, FillRule, GradientStop, LinearGradient, Paint, Path, PathBuilder, Pixmap, Point,
    SpreadMode, Stroke, Transform,
};
use ttf_parser::{Face, OutlineBuilder};

struct Outline(PathBuilder);
impl OutlineBuilder for Outline {
    fn move_to(&mut self, x: f32, y: f32) {
        self.0.move_to(x, y);
    }
    fn line_to(&mut self, x: f32, y: f32) {
        self.0.line_to(x, y);
    }
    fn quad_to(&mut self, x1: f32, y1: f32, x: f32, y: f32) {
        self.0.quad_to(x1, y1, x, y);
    }
    fn curve_to(&mut self, x1: f32, y1: f32, x2: f32, y2: f32, x: f32, y: f32) {
        self.0.cubic_to(x1, y1, x2, y2, x, y);
    }
    fn close(&mut self) {
        self.0.close();
    }
}

fn outline(data: &[u8], index: u32, letter: char) -> Option<Path> {
    let face = Face::parse(data, index).ok()?;
    let mut path = Outline(PathBuilder::new());
    face.outline_glyph(face.glyph_index(letter)?, &mut path)?;
    path.0.finish()
}

fn glyph(name: &str) -> Path {
    let letter = name
        .trim()
        .chars()
        .next()
        .and_then(|c| c.to_uppercase().next())
        .unwrap_or('W');
    let bundled = epaint_default_fonts::UBUNTU_LIGHT;
    // Only consult installed fonts for scripts outside the embedded typeface.
    outline(bundled, 0, letter)
        .or_else(|| {
            let mut db = fontdb::Database::new();
            db.load_system_fonts();
            db.faces().find_map(|face| {
                db.with_face_data(face.id, |bytes, i| outline(bytes, i, letter))
                    .flatten()
            })
        })
        .unwrap_or_else(|| outline(bundled, 0, 'W').expect("embedded W"))
}

pub(super) fn monogram(name: &str, theme: Option<&str>) -> RgbaImage {
    let [r, g, b, _] = theme
        .and_then(|s| s.parse::<csscolorparser::Color>().ok())
        .map(|c| c.to_rgba8())
        .unwrap_or([45, 106, 226, 255]);
    let light = 299 * r as u32 + 587 * g as u32 + 114 * b as u32 > 150000;
    let tint = |v: u8| (v as f32 * 0.78 + 56.) as u8;
    let shade = |v: u8| (v as f32 * 0.68) as u8;
    let gradient = LinearGradient::new(
        Point::from_xy(32., 0.),
        Point::from_xy(216., 256.),
        vec![
            GradientStop::new(0., Color::from_rgba8(tint(r), tint(g), tint(b), 255)),
            GradientStop::new(0.45, Color::from_rgba8(r, g, b, 255)),
            GradientStop::new(1., Color::from_rgba8(shade(r), shade(g), shade(b), 255)),
        ],
        SpreadMode::Pad,
        Transform::identity(),
    )
    .unwrap();
    let mut paint = Paint {
        shader: gradient,
        anti_alias: true,
        ..Default::default()
    };
    let mut pixmap = Pixmap::new(256, 256).unwrap();
    let mut tile = PathBuilder::new();
    tile.move_to(64., 0.);
    tile.line_to(192., 0.);
    tile.cubic_to(236., 0., 256., 20., 256., 64.);
    tile.line_to(256., 192.);
    tile.cubic_to(256., 236., 236., 256., 192., 256.);
    tile.line_to(64., 256.);
    tile.cubic_to(20., 256., 0., 236., 0., 192.);
    tile.line_to(0., 64.);
    tile.cubic_to(0., 20., 20., 0., 64., 0.);
    tile.close();
    pixmap.fill_path(
        &tile.finish().unwrap(),
        &paint,
        FillRule::Winding,
        Transform::identity(),
        None,
    );
    let glyph = glyph(name);
    let rect = glyph.bounds();
    let scale = (152. / rect.width()).min(136. / rect.height());
    // Font coordinates are y-up. Center the ink, not the advance box.
    let transform = Transform::from_row(
        scale,
        0.,
        0.,
        -scale,
        128. - scale * (rect.left() + rect.right()) / 2.,
        128. + scale * (rect.top() + rect.bottom()) / 2.,
    );
    paint.set_color(if light {
        Color::from_rgba8(19, 25, 39, 255)
    } else {
        Color::WHITE
    });
    pixmap.fill_path(&glyph, &paint, FillRule::Winding, transform, None);
    let stroke = Stroke {
        width: 6. / scale,
        line_join: tiny_skia::LineJoin::Round,
        ..Default::default()
    };
    pixmap.stroke_path(&glyph, &paint, &stroke, transform, None);
    RgbaImage::from_fn(256, 256, |x, y| {
        let p = pixmap.pixel(x, y).unwrap().demultiply();
        Rgba([p.red(), p.green(), p.blue(), p.alpha()])
    })
}

/// Encode four PNG frames. Keep source aspect ratio and pad with transparency.
pub fn synthesize_ico(
    icon_bytes: Option<&[u8]>,
    app_name: &str,
    theme_color: Option<&str>,
) -> Result<Vec<u8>> {
    let source = match icon_bytes.filter(|bytes| !bytes.is_empty()) {
        Some(bytes) => decode(bytes)?,
        None => monogram(app_name, theme_color),
    };
    ico(&source)
}

pub(super) fn ico(source: &RgbaImage) -> Result<Vec<u8>> {
    let mut frames = Vec::new();
    for size in [16, 32, 48, 256] {
        frames.push(IcoFrame::as_png(
            &square(source, size),
            size,
            size,
            ExtendedColorType::Rgba8,
        )?);
    }
    let mut bytes = Vec::new();
    IcoEncoder::new(&mut bytes).encode_images(&frames)?;
    // image writes zero for wPlanes. Explicitly specify one color plane
    // in each ICONDIRENTRY for Windows readers that check this field.
    for entry in bytes[6..]
        .as_chunks_mut::<16>()
        .0
        .iter_mut()
        .take(frames.len())
    {
        entry[4..6].copy_from_slice(&1u16.to_le_bytes());
    }
    Ok(bytes)
}

pub(super) fn decode(bytes: &[u8]) -> Result<RgbaImage> {
    use image::ImageFormat::*;
    let invalid = || std::io::Error::new(std::io::ErrorKind::InvalidData, "invalid icon");
    let format = image::guess_format(bytes)?;
    if !matches!(format, Png | Ico | Jpeg | WebP | Gif | Bmp) {
        return Err(invalid().into());
    }
    if format == Ico {
        return decode_ico(bytes).ok_or_else(|| invalid().into());
    }
    decode_frame(bytes, format)
}

fn decode_frame(bytes: &[u8], format: image::ImageFormat) -> Result<RgbaImage> {
    let mut reader = ImageReader::with_format(Cursor::new(bytes), format);
    let mut limits = Limits::default();
    limits.max_image_width = Some(2048);
    limits.max_image_height = Some(2048);
    limits.max_alloc = Some(32 << 20);
    reader.limits(limits);
    let image = reader.decode()?.into_rgba8();
    if image.width() == 0 || image.height() == 0 {
        return Err(std::io::Error::new(std::io::ErrorKind::InvalidData, "empty icon").into());
    }
    Ok(image)
}

// image's ICO decoder ranks bit depth before area. Give it one bounded
// directory entry at a time so a high-depth thumbnail cannot win.
fn decode_ico(bytes: &[u8]) -> Option<RgbaImage> {
    let count = u16::from_le_bytes(bytes.get(4..6)?.try_into().ok()?) as usize;
    let mut entries = bytes.get(6..6 + count * 16)?.as_chunks::<16>().0.to_vec();
    let side = |n: u8| if n == 0 { 256 } else { u32::from(n) };
    entries.sort_by_key(|e| {
        std::cmp::Reverse((side(e[0]) * side(e[1]), u16::from_le_bytes([e[6], e[7]])))
    });
    entries.into_iter().take(32).find_map(|entry| {
        let len = u32::from_le_bytes(entry[8..12].try_into().ok()?) as usize;
        let offset = u32::from_le_bytes(entry[12..16].try_into().ok()?) as usize;
        let payload = bytes.get(offset..offset.checked_add(len)?)?;
        // The ICO decoder only accepts RGBA8 embedded PNGs. Decode the PNG
        // directly to support RGB and indexed icons with the same limits.
        if payload.starts_with(b"\x89PNG\r\n\x1a\n") {
            let image = decode_frame(payload, image::ImageFormat::Png).ok()?;
            return (image.dimensions() == (side(entry[0]), side(entry[1]))).then_some(image);
        }
        let mut frame = vec![0, 0, 1, 0, 1, 0];
        frame.extend_from_slice(&entry[..12]);
        frame.extend_from_slice(&22u32.to_le_bytes());
        frame.extend_from_slice(payload);
        decode_frame(&frame, image::ImageFormat::Ico).ok()
    })
}

fn square(source: &RgbaImage, size: u32) -> RgbaImage {
    let side = source.width().max(source.height());
    let scaled = |d: u32| ((d * size + side / 2) / side).max(1);
    let (w, h) = (scaled(source.width()), scaled(source.height()));
    let resized = imageops::resize(source, w, h, FilterType::Lanczos3);
    let mut square = RgbaImage::new(size, size);
    imageops::replace(
        &mut square,
        &resized,
        ((size - w) / 2).into(),
        ((size - h) / 2).into(),
    );
    square
}

pub(super) fn png(source: &RgbaImage, size: u32) -> Result<Vec<u8>> {
    let mut out = Cursor::new(Vec::new());
    square(source, size).write_to(&mut out, image::ImageFormat::Png)?;
    Ok(out.into_inner())
}

/// Modern ICNS chunks store PNG images. Lengths include the 8-byte
/// chunk header, in big-endian order, including the container itself.
pub(super) fn icns(source: &RgbaImage) -> Result<(Vec<u8>, Vec<u8>)> {
    let mut bytes = b"icns    ".to_vec();
    let mut frame = Vec::new();
    for (tag, size) in [
        (b"icp4", 16),
        (b"icp5", 32),
        (b"icp6", 64),
        (b"ic07", 128),
        (b"ic08", 256),
        (b"ic09", 512),
        (b"ic10", 1024),
    ] {
        frame = png(source, size)?;
        bytes.extend(tag);
        bytes.extend((frame.len() as u32 + 8).to_be_bytes());
        bytes.extend_from_slice(&frame);
    }
    let length = bytes.len() as u32;
    bytes[4..8].copy_from_slice(&length.to_be_bytes());
    Ok((bytes, frame))
}
