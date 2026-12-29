use fast_image_resize::{
    FilterType, PixelType, ResizeAlg, ResizeOptions, Resizer, images::Image as FirImage,
};
use image::metadata::Orientation;
use image::{
    DynamicImage, GrayAlphaImage, GrayImage, ImageDecoder, ImageFormat, ImageReader, Limits,
    RgbImage, RgbaImage,
};
use std::io::Cursor;
use std::panic::{self, AssertUnwindSafe};
use std::slice;

pub const ERR_INVALID_ARGS: i32 = -1;
pub const ERR_UNSUPPORTED_OR_CORRUPT: i32 = -2;
pub const ERR_DIMENSIONS_EXCEEDED: i32 = -3;
pub const ERR_DECODE_FAILED: i32 = -4;
pub const ERR_RESIZE_FAILED: i32 = -5;
pub const ERR_ENCODE_FAILED: i32 = -6;
pub const ERR_INTERNAL_PANIC: i32 = -7;

pub const FMT_WEBP: u8 = 1;
pub const FMT_JPEG: u8 = 2;

const MAX_ALLOC_HEADROOM_BYTES: u64 = 32 * 1024 * 1024;

fn compute_max_alloc(max_input_pixels: u64) -> u64 {
    max_input_pixels
        .saturating_mul(4)
        .saturating_add(MAX_ALLOC_HEADROOM_BYTES)
}

fn validate_dimensions(
    w: u32,
    h: u32,
    max_input_pixels: u64,
    max_input_dim: u32,
) -> Result<(), i32> {
    if w == 0 || h == 0 || w > max_input_dim || h > max_input_dim {
        return Err(ERR_DIMENSIONS_EXCEEDED);
    }
    if (w as u64).saturating_mul(h as u64) > max_input_pixels {
        return Err(ERR_DIMENSIONS_EXCEEDED);
    }
    Ok(())
}

fn parse_ffi_len(len: u64) -> Option<usize> {
    if len == 0 {
        return None;
    }
    let len_usize = usize::try_from(len).ok()?;
    (len_usize <= isize::MAX as usize).then_some(len_usize)
}

fn map_png_error(err: png::DecodingError, pre_info: bool) -> i32 {
    match err {
        png::DecodingError::LimitsExceeded => ERR_DIMENSIONS_EXCEEDED,
        _ if pre_info => ERR_UNSUPPORTED_OR_CORRUPT,
        _ => ERR_DECODE_FAILED,
    }
}

/// Decodes PNGs directly with `png::Transformations::EXPAND | png::Transformations::STRIP_16` so
/// 16-bit RGBA/RGB/Grayscale images are stripped to 8-bit during decode (~4 B/px peak instead of
/// ~8 B/px), preventing false `max_alloc` rejections while staying inside container memory limits.
fn decode_png_8bit(
    input: &[u8],
    max_input_pixels: u64,
    max_input_dim: u32,
) -> Result<(DynamicImage, Orientation), i32> {
    let max_alloc = compute_max_alloc(max_input_pixels);
    // The caller-allocated 8-bit output buffer is not counted against `png::Limits::bytes`, so cap
    // internal decoder buffers (row scratch, PLTE, tRNS, iCCP, eXIf) to headroom alone.
    let internal_limit = usize::try_from(MAX_ALLOC_HEADROOM_BYTES).unwrap_or(usize::MAX);
    let mut decoder =
        png::Decoder::new_with_limits(Cursor::new(input), png::Limits { bytes: internal_limit });
    // Miru strips all metadata when re-encoding, so skip text and ICC profile chunks to avoid
    // unnecessary allocations and false failures on malformed profiles.
    decoder.set_ignore_text_chunk(true);
    decoder.set_ignore_iccp_chunk(true);

    // Validate IHDR dimensions before reading metadata chunks or allocating frame buffers.
    let header = decoder
        .read_header_info()
        .map_err(|err| map_png_error(err, true))?;
    validate_dimensions(header.width, header.height, max_input_pixels, max_input_dim)?;

    decoder.set_transformations(png::Transformations::EXPAND | png::Transformations::STRIP_16);
    let mut reader = decoder
        .read_info()
        .map_err(|err| map_png_error(err, true))?;

    let (info_w, info_h) = reader.info().size();
    validate_dimensions(info_w, info_h, max_input_pixels, max_input_dim)?;

    let output_size = reader
        .output_buffer_size()
        .ok_or(ERR_DIMENSIONS_EXCEEDED)?;
    if (output_size as u64) > max_alloc {
        return Err(ERR_DIMENSIONS_EXCEEDED);
    }

    let mut buf = Vec::new();
    buf.try_reserve_exact(output_size)
        .map_err(|_| ERR_DIMENSIONS_EXCEEDED)?;
    buf.resize(output_size, 0);

    let output_info = reader
        .next_frame(&mut buf)
        .map_err(|err| map_png_error(err, false))?;
    validate_dimensions(
        output_info.width,
        output_info.height,
        max_input_pixels,
        max_input_dim,
    )?;
    buf.truncate(output_info.buffer_size());

    if reader.info().exif_metadata.is_none() && !reader.info().is_animated() {
        let _ = reader.finish();
    }

    let orientation = reader
        .info()
        .exif_metadata
        .as_deref()
        .and_then(Orientation::from_exif_chunk)
        .unwrap_or(Orientation::NoTransforms);

    let img = match (output_info.color_type, output_info.bit_depth) {
        (png::ColorType::Grayscale, png::BitDepth::Eight) => {
            GrayImage::from_raw(output_info.width, output_info.height, buf)
                .map(DynamicImage::ImageLuma8)
        }
        (png::ColorType::GrayscaleAlpha, png::BitDepth::Eight) => {
            GrayAlphaImage::from_raw(output_info.width, output_info.height, buf)
                .map(DynamicImage::ImageLumaA8)
        }
        (png::ColorType::Rgb, png::BitDepth::Eight) => {
            RgbImage::from_raw(output_info.width, output_info.height, buf)
                .map(DynamicImage::ImageRgb8)
        }
        (png::ColorType::Rgba, png::BitDepth::Eight) => {
            RgbaImage::from_raw(output_info.width, output_info.height, buf)
                .map(DynamicImage::ImageRgba8)
        }
        _ => return Err(ERR_DECODE_FAILED),
    }
    .ok_or(ERR_DECODE_FAILED)?;

    Ok((img, orientation))
}

fn decode_with_image_reader(
    mut reader: ImageReader<Cursor<&[u8]>>,
    max_input_pixels: u64,
    max_input_dim: u32,
) -> Result<(DynamicImage, Orientation), i32> {
    // Set strict allocation and dimension bounds BEFORE creating the decoder so malformed headers
    // or decompression bombs are rejected without allocating large pixel buffers.
    let mut limits = Limits::default();
    limits.max_image_width = Some(max_input_dim);
    limits.max_image_height = Some(max_input_dim);
    limits.max_alloc = Some(compute_max_alloc(max_input_pixels));
    reader.limits(limits);

    let mut decoder = reader.into_decoder().map_err(|err| match err {
        image::ImageError::Limits(_) => ERR_DIMENSIONS_EXCEEDED,
        _ => ERR_UNSUPPORTED_OR_CORRUPT,
    })?;

    let (raw_w, raw_h) = decoder.dimensions();
    validate_dimensions(raw_w, raw_h, max_input_pixels, max_input_dim)?;

    let orientation = decoder.orientation().unwrap_or(Orientation::NoTransforms);
    let img = DynamicImage::from_decoder(decoder).map_err(|err| match err {
        image::ImageError::Limits(_) => ERR_DIMENSIONS_EXCEEDED,
        _ => ERR_DECODE_FAILED,
    })?;
    Ok((img, orientation))
}

fn fit_dimensions(src_w: u32, src_h: u32, max_w: u32, max_h: u32) -> (u32, u32) {
    let eff_w = if max_w == 0 { src_w } else { max_w };
    let eff_h = if max_h == 0 { src_h } else { max_h };
    if src_w <= eff_w && src_h <= eff_h {
        return (src_w, src_h);
    }
    let scale = (eff_w as f64 / src_w as f64).min(eff_h as f64 / src_h as f64);
    let dst_w = ((src_w as f64 * scale).round() as u32).max(1);
    let dst_h = ((src_h as f64 * scale).round() as u32).max(1);
    (dst_w, dst_h)
}

fn process_image(
    input: &[u8],
    max_width: u32,
    max_height: u32,
    max_input_pixels: u64,
    max_input_dim: u32,
    out_format: u8,
    quality: u8,
) -> Result<(Vec<u8>, u32, u32), i32> {
    if (out_format != FMT_WEBP && out_format != FMT_JPEG)
        || max_input_pixels == 0
        || max_input_dim == 0
    {
        return Err(ERR_INVALID_ARGS);
    }

    let reader = ImageReader::new(Cursor::new(input))
        .with_guessed_format()
        .map_err(|_| ERR_UNSUPPORTED_OR_CORRUPT)?;
    let Some(format) = reader.format() else {
        return Err(ERR_UNSUPPORTED_OR_CORRUPT);
    };

    let (mut img, orientation) = if format == ImageFormat::Png {
        decode_png_8bit(input, max_input_pixels, max_input_dim)?
    } else {
        decode_with_image_reader(reader, max_input_pixels, max_input_dim)?
    };
    img.apply_orientation(orientation);

    let keep_alpha = out_format == FMT_WEBP && img.color().has_alpha();
    let src_w = img.width();
    let src_h = img.height();
    let (dst_w, dst_h) = fit_dimensions(src_w, src_h, max_width, max_height);

    let resized_bytes: Vec<u8> = if keep_alpha {
        let rgba = img.into_rgba8();
        if dst_w == src_w && dst_h == src_h {
            rgba.into_raw()
        } else {
            resize_pixels(src_w, src_h, dst_w, dst_h, rgba.into_raw(), PixelType::U8x4)?
        }
    } else {
        let rgb = img.into_rgb8();
        if dst_w == src_w && dst_h == src_h {
            rgb.into_raw()
        } else {
            resize_pixels(src_w, src_h, dst_w, dst_h, rgb.into_raw(), PixelType::U8x3)?
        }
    };

    let q = quality.clamp(1, 100);
    let encoded = match out_format {
        FMT_WEBP => {
            let mem = if keep_alpha {
                webp::Encoder::from_rgba(&resized_bytes, dst_w, dst_h)
                    .encode_simple(false, q as f32)
                    .map_err(|_| ERR_ENCODE_FAILED)?
            } else {
                webp::Encoder::from_rgb(&resized_bytes, dst_w, dst_h)
                    .encode_simple(false, q as f32)
                    .map_err(|_| ERR_ENCODE_FAILED)?
            };
            mem.to_vec()
        }
        FMT_JPEG => {
            let mut buf = Vec::with_capacity(((dst_w as usize * dst_h as usize) / 4).max(1024));
            let enc = jpeg_encoder::Encoder::new(&mut buf, q);
            enc.encode(
                &resized_bytes,
                u16::try_from(dst_w).map_err(|_| ERR_ENCODE_FAILED)?,
                u16::try_from(dst_h).map_err(|_| ERR_ENCODE_FAILED)?,
                jpeg_encoder::ColorType::Rgb,
            )
            .map_err(|_| ERR_ENCODE_FAILED)?;
            buf
        }
        _ => return Err(ERR_INVALID_ARGS),
    };

    Ok((encoded, dst_w, dst_h))
}

fn resize_pixels(
    src_w: u32,
    src_h: u32,
    dst_w: u32,
    dst_h: u32,
    src_bytes: Vec<u8>,
    pixel_type: PixelType,
) -> Result<Vec<u8>, i32> {
    let src_fir =
        FirImage::from_vec_u8(src_w, src_h, src_bytes, pixel_type).map_err(|_| ERR_RESIZE_FAILED)?;
    let mut dst_fir = FirImage::new(dst_w, dst_h, pixel_type);
    let mut resizer = Resizer::new();
    let opts = ResizeOptions::new().resize_alg(ResizeAlg::Convolution(FilterType::Lanczos3));
    resizer
        .resize(&src_fir, &mut dst_fir, &opts)
        .map_err(|_| ERR_RESIZE_FAILED)?;
    Ok(dst_fir.into_vec())
}

/// Decodes an input JPEG/PNG/WebP image, validates dimensions before pixel allocation, applies EXIF
/// orientation, downscales without upscaling to fit inside `(max_width, max_height)`, and encodes to
/// WebP (`out_format = 1`) or JPEG (`out_format = 2`) with metadata stripped.
///
/// Lengths use fixed-width `u64` / `*mut u64` so the C ABI matches Java FFM `ValueLayout.JAVA_LONG`
/// unconditionally on both 32-bit and 64-bit hosts.
///
/// On success (`0`), caller owns `*out_ptr` of length `*out_len` and MUST release it via `miru_img_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn miru_img_resize(
    in_ptr: *const u8,
    in_len: u64,
    max_width: u32,
    max_height: u32,
    max_input_pixels: u64,
    max_input_dim: u32,
    out_format: u8,
    quality: u8,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_w: *mut u32,
    out_h: *mut u32,
) -> i32 {
    if in_ptr.is_null() || out_ptr.is_null() || out_len.is_null() {
        return ERR_INVALID_ARGS;
    }
    let Some(in_len_usize) = parse_ffi_len(in_len) else {
        return ERR_INVALID_ARGS;
    };
    panic::catch_unwind(AssertUnwindSafe(|| {
        let input = unsafe { slice::from_raw_parts(in_ptr, in_len_usize) };
        match process_image(
            input,
            max_width,
            max_height,
            max_input_pixels,
            max_input_dim,
            out_format,
            quality,
        ) {
            Ok((bytes, w, h)) => {
                let len = bytes.len();
                let ptr = Box::into_raw(bytes.into_boxed_slice()) as *mut u8;
                unsafe {
                    *out_ptr = ptr;
                    *out_len = len as u64;
                    if !out_w.is_null() {
                        *out_w = w;
                    }
                    if !out_h.is_null() {
                        *out_h = h;
                    }
                }
                0
            }
            Err(code) => code,
        }
    }))
    .unwrap_or(ERR_INTERNAL_PANIC)
}

/// Releases a buffer returned by `miru_img_resize`.
///
/// `len` uses fixed-width `u64` to match `miru_img_resize` and Java FFM `ValueLayout.JAVA_LONG`
/// unconditionally on both 32-bit and 64-bit hosts.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn miru_img_free(ptr: *mut u8, len: u64) {
    if !ptr.is_null()
        && let Some(len_usize) = parse_ffi_len(len)
    {
        let _ = panic::catch_unwind(AssertUnwindSafe(|| unsafe {
            drop(Box::from_raw(std::ptr::slice_from_raw_parts_mut(
                ptr, len_usize,
            )));
        }));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{ImageFormat, RgbImage, RgbaImage};
    use std::io::Write;

    const DEFAULT_MAX_PIXELS: u64 = 16_000_000;
    const DEFAULT_MAX_DIM: u32 = 8_192;

    fn make_png(w: u32, h: u32, alpha: bool) -> Vec<u8> {
        let mut out = Cursor::new(Vec::new());
        if alpha {
            let img = RgbaImage::from_fn(w, h, |x, y| {
                image::Rgba([(x % 256) as u8, (y % 256) as u8, 128, 200])
            });
            img.write_to(&mut out, ImageFormat::Png).unwrap();
        } else {
            let img = RgbImage::from_fn(w, h, |x, y| {
                image::Rgb([(x % 256) as u8, (y % 256) as u8, ((x + y) % 256) as u8])
            });
            img.write_to(&mut out, ImageFormat::Png).unwrap();
        }
        out.into_inner()
    }

    fn encode_png_with(
        w: u32,
        h: u32,
        color_type: png::ColorType,
        bit_depth: png::BitDepth,
        palette: Option<&[u8]>,
        trns: Option<&[u8]>,
        row_fn: impl Fn(u32) -> Vec<u8>,
    ) -> Vec<u8> {
        let mut out = Vec::new();
        {
            let mut encoder = png::Encoder::new(&mut out, w, h);
            encoder.set_color(color_type);
            encoder.set_depth(bit_depth);
            encoder.set_compression(png::Compression::Fast);
            if let Some(p) = palette {
                encoder.set_palette(p);
            }
            if let Some(t) = trns {
                encoder.set_trns(t);
            }
            let mut writer = encoder.write_header().unwrap();
            let mut stream = writer.stream_writer().unwrap();
            for y in 0..h {
                stream.write_all(&row_fn(y)).unwrap();
            }
            stream.finish().unwrap();
        }
        out
    }

    fn zlib_store(data: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(data.len() + (data.len() / 65_535 + 1) * 5 + 6);
        out.extend_from_slice(&[0x78, 0x01]);
        let chunks: Vec<&[u8]> = data.chunks(65_535).collect();
        for (idx, chunk) in chunks.iter().enumerate() {
            let bfinal = u8::from(idx + 1 == chunks.len());
            let len = chunk.len() as u16;
            out.push(bfinal);
            out.extend_from_slice(&len.to_le_bytes());
            out.extend_from_slice(&(!len).to_le_bytes());
            out.extend_from_slice(chunk);
        }
        let mut s1: u32 = 1;
        let mut s2: u32 = 0;
        for &b in data {
            s1 = (s1 + b as u32) % 65_521;
            s2 = (s2 + s1) % 65_521;
        }
        out.extend_from_slice(&((s2 << 16) | s1).to_be_bytes());
        out
    }

    fn push_png_chunk(out: &mut Vec<u8>, chunk_type: &[u8; 4], data: &[u8]) {
        out.extend_from_slice(&(data.len() as u32).to_be_bytes());
        out.extend_from_slice(chunk_type);
        out.extend_from_slice(data);
        let mut crc_input = Vec::with_capacity(4 + data.len());
        crc_input.extend_from_slice(chunk_type);
        crc_input.extend_from_slice(data);
        out.extend_from_slice(&crc32_ieee(&crc_input).to_be_bytes());
    }

    fn make_adam7_16bit_rgba_png(w: u32, h: u32) -> Vec<u8> {
        const PASSES: [(u32, u32, u32, u32); 7] = [
            (0, 0, 8, 8),
            (4, 0, 8, 8),
            (0, 4, 4, 8),
            (2, 0, 4, 4),
            (0, 2, 2, 4),
            (1, 0, 2, 2),
            (0, 1, 1, 2),
        ];
        let mut raw = Vec::new();
        for (x0, y0, dx, dy) in PASSES {
            if x0 >= w || y0 >= h {
                continue;
            }
            let mut y = y0;
            while y < h {
                raw.push(0); // filter: None
                let mut x = x0;
                while x < w {
                    let r = (((x % 256) as u16) << 8) | 0x34;
                    raw.extend_from_slice(&r.to_be_bytes());
                    raw.extend_from_slice(&0x8022u16.to_be_bytes());
                    raw.extend_from_slice(&0xC055u16.to_be_bytes());
                    raw.extend_from_slice(&0xE077u16.to_be_bytes());
                    x += dx;
                }
                y += dy;
            }
        }
        let mut png_bytes = vec![137, 80, 78, 71, 13, 10, 26, 10];
        let mut ihdr = Vec::with_capacity(13);
        ihdr.extend_from_slice(&w.to_be_bytes());
        ihdr.extend_from_slice(&h.to_be_bytes());
        ihdr.extend_from_slice(&[16, 6, 0, 0, 1]); // 16-bit RGBA, Adam7 interlaced
        push_png_chunk(&mut png_bytes, b"IHDR", &ihdr);
        push_png_chunk(&mut png_bytes, b"IDAT", &zlib_store(&raw));
        push_png_chunk(&mut png_bytes, b"IEND", &[]);
        png_bytes
    }

    fn make_png_16bit_large(w: u32, h: u32, alpha: bool) -> Vec<u8> {
        let (color_type, channels) = if alpha {
            (png::ColorType::Rgba, 4usize)
        } else {
            (png::ColorType::Rgb, 3usize)
        };
        let mut row = Vec::with_capacity(w as usize * channels * 2);
        for x in 0..w {
            let r = ((x % 256) as u16) << 8 | 0x34;
            let g = 0x8022u16;
            let b = 0xC055u16;
            row.extend_from_slice(&r.to_be_bytes());
            row.extend_from_slice(&g.to_be_bytes());
            row.extend_from_slice(&b.to_be_bytes());
            if alpha {
                row.extend_from_slice(&0xE077u16.to_be_bytes());
            }
        }
        encode_png_with(
            w,
            h,
            color_type,
            png::BitDepth::Sixteen,
            None,
            None,
            |_| row.clone(),
        )
    }

    fn make_png_header_only(w: u32, h: u32, bit_depth: u8, color_type: u8) -> Vec<u8> {
        let mut out = vec![137, 80, 78, 71, 13, 10, 26, 10];
        let mut ihdr = Vec::with_capacity(13);
        ihdr.extend_from_slice(&w.to_be_bytes());
        ihdr.extend_from_slice(&h.to_be_bytes());
        ihdr.extend_from_slice(&[bit_depth, color_type, 0, 0, 0]);
        push_png_chunk(&mut out, b"IHDR", &ihdr);
        out
    }

    fn crc32_ieee(bytes: &[u8]) -> u32 {
        let mut crc = !0u32;
        for &b in bytes {
            crc ^= b as u32;
            for _ in 0..8 {
                let mask = (crc & 1).wrapping_neg();
                crc = (crc >> 1) ^ (0xEDB8_8320 & mask);
            }
        }
        !crc
    }

    fn insert_png_chunk(
        png_bytes: &mut Vec<u8>,
        insert_at: usize,
        chunk_type: &[u8; 4],
        data: &[u8],
    ) {
        let mut chunk = Vec::with_capacity(12 + data.len());
        chunk.extend_from_slice(&(data.len() as u32).to_be_bytes());
        chunk.extend_from_slice(chunk_type);
        chunk.extend_from_slice(data);
        let mut crc_input = Vec::with_capacity(4 + data.len());
        crc_input.extend_from_slice(chunk_type);
        crc_input.extend_from_slice(data);
        chunk.extend_from_slice(&crc32_ieee(&crc_input).to_be_bytes());
        png_bytes.splice(insert_at..insert_at, chunk);
    }

    fn make_exif_orientation_tiff(orientation: u16) -> Vec<u8> {
        let mut exif = Vec::new();
        exif.extend_from_slice(b"II"); // little-endian TIFF
        exif.extend_from_slice(&42u16.to_le_bytes());
        exif.extend_from_slice(&8u32.to_le_bytes()); // IFD0 offset
        exif.extend_from_slice(&1u16.to_le_bytes()); // entry count
        exif.extend_from_slice(&0x0112u16.to_le_bytes()); // Orientation tag
        exif.extend_from_slice(&3u16.to_le_bytes()); // SHORT
        exif.extend_from_slice(&1u32.to_le_bytes()); // count
        exif.extend_from_slice(&orientation.to_le_bytes());
        exif.extend_from_slice(&0u16.to_le_bytes()); // padding
        exif.extend_from_slice(&0u32.to_le_bytes()); // next IFD offset
        exif
    }

    #[test]
    fn downscales_png_to_webp_preserving_aspect_ratio() {
        let input = make_png(600, 900, false);
        let (bytes, w, h) = process_image(&input, 320, 0, 40_000_000, 8192, FMT_WEBP, 80).unwrap();
        assert_eq!((w, h), (320, 480));
        assert_eq!(&bytes[0..4], b"RIFF");
        assert_eq!(&bytes[8..12], b"WEBP");
    }

    #[test]
    fn does_not_upscale_small_images() {
        let input = make_png(100, 150, false);
        let (_, w, h) = process_image(&input, 320, 320, 40_000_000, 8192, FMT_WEBP, 80).unwrap();
        assert_eq!((w, h), (100, 150));
    }

    #[test]
    fn encodes_jpeg_fallback_and_strips_alpha() {
        let input = make_png(400, 400, true);
        let (bytes, w, h) = process_image(&input, 200, 200, 40_000_000, 8192, FMT_JPEG, 80).unwrap();
        assert_eq!((w, h), (200, 200));
        assert_eq!(&bytes[0..3], &[0xFF, 0xD8, 0xFF]);
    }

    #[test]
    fn preserves_alpha_when_encoding_webp() {
        let input = make_png(400, 400, true);
        let (bytes, w, h) = process_image(&input, 128, 128, 40_000_000, 8192, FMT_WEBP, 80).unwrap();
        assert_eq!((w, h), (128, 128));
        let decoded = image::load_from_memory(&bytes).unwrap();
        assert!(decoded.color().has_alpha());
    }

    #[test]
    fn decodes_16bit_rgba_and_rgb_pngs_at_16mp_without_false_bomb_rejection() {
        // 4000x4000 = 16 MP: raw 16-bit RGBA would be 128 MB, raw 16-bit RGB would be 96 MB.
        // STRIP_16 keeps the decoded buffer at <= 4 B/px (~61 MiB) so default limits accept both.
        let rgba16 = make_png_16bit_large(4000, 4000, true);
        let (webp, w, h) =
            process_image(&rgba16, 160, 160, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_WEBP, 80)
                .unwrap();
        assert_eq!((w, h), (160, 160));
        let decoded = image::load_from_memory(&webp).unwrap().to_rgba8();
        assert!(decoded.get_pixel(80, 80)[3] < 240);

        let rgb16 = make_png_16bit_large(4000, 4000, false);
        let (jpeg, jw, jh) =
            process_image(&rgb16, 160, 160, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_JPEG, 85)
                .unwrap();
        assert_eq!((jw, jh), (160, 160));
        assert_eq!(&jpeg[0..3], &[0xFF, 0xD8, 0xFF]);
    }

    #[test]
    fn decodes_16bit_color_variants_interlaced_adam7_and_palette_trns() {
        // 16-bit RGB color accuracy
        let rgb16 = encode_png_with(
            64,
            48,
            png::ColorType::Rgb,
            png::BitDepth::Sixteen,
            None,
            None,
            |_| {
                let mut row = Vec::with_capacity(64 * 6);
                for _ in 0..64 {
                    row.extend_from_slice(&0xE0FFu16.to_be_bytes());
                    row.extend_from_slice(&0x4011u16.to_be_bytes());
                    row.extend_from_slice(&0x2088u16.to_be_bytes());
                }
                row
            },
        );
        let (rgb_webp, w, h) =
            process_image(&rgb16, 64, 48, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_WEBP, 95)
                .unwrap();
        assert_eq!((w, h), (64, 48));
        let px = image::load_from_memory(&rgb_webp).unwrap().to_rgb8();
        let center = px.get_pixel(32, 24);
        assert!(center[0] > 200 && center[1] < 90 && center[2] < 60, "unexpected rgb: {center:?}");

        // 16-bit Grayscale
        let gray16 = encode_png_with(
            64,
            48,
            png::ColorType::Grayscale,
            png::BitDepth::Sixteen,
            None,
            None,
            |_| {
                let mut row = Vec::with_capacity(64 * 2);
                for _ in 0..64 {
                    row.extend_from_slice(&0xB020u16.to_be_bytes());
                }
                row
            },
        );
        let (gray_webp, gw, gh) =
            process_image(&gray16, 64, 48, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_WEBP, 95)
                .unwrap();
        assert_eq!((gw, gh), (64, 48));
        let g_decoded = image::load_from_memory(&gray_webp).unwrap().to_rgb8();
        let g_px = g_decoded.get_pixel(32, 24);
        assert!((g_px[0] as i32 - 0xB0).abs() < 12);

        // 16-bit Grayscale + Alpha
        let ga16 = encode_png_with(
            64,
            48,
            png::ColorType::GrayscaleAlpha,
            png::BitDepth::Sixteen,
            None,
            None,
            |_| {
                let mut row = Vec::with_capacity(64 * 4);
                for _ in 0..64 {
                    row.extend_from_slice(&0x9010u16.to_be_bytes());
                    row.extend_from_slice(&0x6040u16.to_be_bytes());
                }
                row
            },
        );
        let (ga_webp, _, _) =
            process_image(&ga16, 64, 48, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_WEBP, 95)
                .unwrap();
        let ga_decoded = image::load_from_memory(&ga_webp).unwrap();
        assert!(ga_decoded.color().has_alpha());
        assert!((ga_decoded.to_rgba8().get_pixel(32, 24)[3] as i32 - 0x60).abs() < 8);

        // 16-bit RGB + tRNS transparency
        let rgb16_trns = encode_png_with(
            32,
            32,
            png::ColorType::Rgb,
            png::BitDepth::Sixteen,
            None,
            Some(&[0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC]),
            |y| {
                let mut row = Vec::with_capacity(32 * 6);
                for _ in 0..32 {
                    if y < 16 {
                        row.extend_from_slice(&[0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC]);
                    } else {
                        row.extend_from_slice(&[0xFF, 0x00, 0x00, 0x00, 0x00, 0x00]);
                    }
                }
                row
            },
        );
        let (trns16_webp, _, _) = process_image(
            &rgb16_trns,
            32,
            32,
            DEFAULT_MAX_PIXELS,
            DEFAULT_MAX_DIM,
            FMT_WEBP,
            95,
        )
        .unwrap();
        let trns16_img = image::load_from_memory(&trns16_webp).unwrap();
        assert!(trns16_img.color().has_alpha());
        assert_eq!(trns16_img.to_rgba8().get_pixel(16, 4)[3], 0);
        assert_eq!(trns16_img.to_rgba8().get_pixel(16, 28)[3], 255);

        // Interlaced Adam7 16-bit RGBA PNG
        let interlaced = make_adam7_16bit_rgba_png(256, 192);
        let (adam7_webp, aw, ah) = process_image(
            &interlaced,
            128,
            128,
            DEFAULT_MAX_PIXELS,
            DEFAULT_MAX_DIM,
            FMT_WEBP,
            90,
        )
        .unwrap();
        assert_eq!((aw, ah), (128, 96));
        let adam7_img = image::load_from_memory(&adam7_webp).unwrap();
        assert!(adam7_img.color().has_alpha());
        assert!((adam7_img.to_rgba8().get_pixel(64, 48)[3] as i32 - 0xE0).abs() < 8);

        // Indexed / Palette PNG with tRNS transparency
        let palette = [255u8, 0, 0, 0, 200, 0];
        let trns = [0u8, 255];
        let indexed = encode_png_with(
            32,
            32,
            png::ColorType::Indexed,
            png::BitDepth::Eight,
            Some(&palette),
            Some(&trns),
            |y| vec![if y < 16 { 0 } else { 1 }; 32],
        );
        let (idx_webp, iw, ih) =
            process_image(&indexed, 32, 32, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_WEBP, 95)
                .unwrap();
        assert_eq!((iw, ih), (32, 32));
        let idx_img = image::load_from_memory(&idx_webp).unwrap();
        assert!(idx_img.color().has_alpha());
        assert_eq!(idx_img.to_rgba8().get_pixel(16, 4)[3], 0);
        assert_eq!(idx_img.to_rgba8().get_pixel(16, 28)[3], 255);
        let (idx_jpeg, _, _) =
            process_image(&indexed, 32, 32, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_JPEG, 85)
                .unwrap();
        assert_eq!(&idx_jpeg[0..3], &[0xFF, 0xD8, 0xFF]);

        // Sub-8-bit (4-bit) Grayscale PNG expands cleanly
        let gray4 = encode_png_with(
            32,
            32,
            png::ColorType::Grayscale,
            png::BitDepth::Four,
            None,
            None,
            |_| vec![0xF0; 16],
        );
        let (_, g4w, g4h) =
            process_image(&gray4, 32, 32, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_WEBP, 85)
                .unwrap();
        assert_eq!((g4w, g4h), (32, 32));
    }

    #[test]
    fn applies_exif_orientation_on_png() {
        // Pre-IDAT eXIf chunk (immediately after signature + IHDR = byte 33)
        let mut pre_idat = make_png(120, 80, false);
        insert_png_chunk(&mut pre_idat, 33, b"eXIf", &make_exif_orientation_tiff(6));
        let (_, w, h) =
            process_image(&pre_idat, 200, 200, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_WEBP, 80)
                .unwrap();
        assert_eq!((w, h), (80, 120));

        // Post-IDAT eXIf chunk (immediately before trailing 12-byte IEND chunk)
        let mut post_idat = make_png(120, 80, false);
        let before_iend = post_idat.len() - 12;
        insert_png_chunk(
            &mut post_idat,
            before_iend,
            b"eXIf",
            &make_exif_orientation_tiff(6),
        );
        let (_, pw, ph) =
            process_image(&post_idat, 200, 200, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_WEBP, 80)
                .unwrap();
        assert_eq!((pw, ph), (80, 120));
    }

    #[test]
    fn ignores_corrupt_iccp_chunk_on_png() {
        let mut png_bytes = make_png(64, 64, false);
        // Valid iCCP framing ("bad\0" + compression method 0 + invalid zlib payload)
        let iccp = b"bad\0\0\xFF\xFF\xFF\xFFcorrupt-profile";
        insert_png_chunk(&mut png_bytes, 33, b"iCCP", iccp);
        let (bytes, w, h) =
            process_image(&png_bytes, 64, 64, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_WEBP, 80)
                .unwrap();
        assert_eq!((w, h), (64, 64));
        assert_eq!(&bytes[8..12], b"WEBP");
    }

    #[test]
    fn transcodes_non_png_jpeg_and_webp_inputs() {
        let src = RgbImage::from_fn(200, 120, |x, y| {
            image::Rgb([(x % 256) as u8, (y % 256) as u8, 100])
        });
        let mut jpeg_in = Cursor::new(Vec::new());
        src.write_to(&mut jpeg_in, ImageFormat::Jpeg).unwrap();
        let (webp_out, w, h) = process_image(
            jpeg_in.get_ref(),
            100,
            100,
            DEFAULT_MAX_PIXELS,
            DEFAULT_MAX_DIM,
            FMT_WEBP,
            80,
        )
        .unwrap();
        assert_eq!((w, h), (100, 60));
        assert_eq!(&webp_out[8..12], b"WEBP");

        let (jpeg_out, jw, jh) = process_image(
            &webp_out,
            50,
            50,
            DEFAULT_MAX_PIXELS,
            DEFAULT_MAX_DIM,
            FMT_JPEG,
            80,
        )
        .unwrap();
        assert_eq!((jw, jh), (50, 30));
        assert_eq!(&jpeg_out[0..3], &[0xFF, 0xD8, 0xFF]);
    }

    #[test]
    fn rejects_pixel_bomb_before_allocating() {
        let input = make_png(500, 500, false);
        let err = process_image(&input, 160, 0, 10_000, 8192, FMT_WEBP, 80).unwrap_err();
        assert_eq!(err, ERR_DIMENSIONS_EXCEEDED);

        let err_dim = process_image(&input, 160, 0, 40_000_000, 400, FMT_WEBP, 80).unwrap_err();
        assert_eq!(err_dim, ERR_DIMENSIONS_EXCEEDED);

        let bomb_8bit = make_png_header_only(10_000, 10_000, 8, 6);
        assert_eq!(
            process_image(
                &bomb_8bit,
                160,
                0,
                DEFAULT_MAX_PIXELS,
                DEFAULT_MAX_DIM,
                FMT_WEBP,
                80
            )
            .unwrap_err(),
            ERR_DIMENSIONS_EXCEEDED
        );

        let bomb_16bit_dim = make_png_header_only(10_000, 10_000, 16, 6);
        assert_eq!(
            process_image(
                &bomb_16bit_dim,
                160,
                0,
                DEFAULT_MAX_PIXELS,
                DEFAULT_MAX_DIM,
                FMT_WEBP,
                80
            )
            .unwrap_err(),
            ERR_DIMENSIONS_EXCEEDED
        );

        let bomb_16bit_pixels = make_png_header_only(4_001, 4_000, 16, 6);
        assert_eq!(
            process_image(
                &bomb_16bit_pixels,
                160,
                0,
                DEFAULT_MAX_PIXELS,
                DEFAULT_MAX_DIM,
                FMT_WEBP,
                80
            )
            .unwrap_err(),
            ERR_DIMENSIONS_EXCEEDED
        );
    }

    #[test]
    fn rejects_corrupt_and_invalid_args() {
        assert_eq!(
            process_image(b"not an image", 160, 0, 40_000_000, 8192, FMT_WEBP, 80).unwrap_err(),
            ERR_UNSUPPORTED_OR_CORRUPT
        );
        assert_eq!(
            process_image(b"abc", 160, 0, 40_000_000, 8192, 99, 80).unwrap_err(),
            ERR_INVALID_ARGS
        );
        let valid = make_png(64, 64, false);
        let truncated = &valid[..valid.len() / 2];
        assert_eq!(
            process_image(truncated, 32, 32, DEFAULT_MAX_PIXELS, DEFAULT_MAX_DIM, FMT_WEBP, 80)
                .unwrap_err(),
            ERR_DECODE_FAILED
        );
    }

    #[test]
    fn ffi_roundtrip_allocates_and_frees_cleanly() {
        let input = make_png(300, 200, false);
        let mut out_ptr: *mut u8 = std::ptr::null_mut();
        let mut out_len: u64 = 0;
        let mut out_w: u32 = 0;
        let mut out_h: u32 = 0;
        let rc = unsafe {
            miru_img_resize(
                input.as_ptr(),
                input.len() as u64,
                150,
                0,
                40_000_000,
                8192,
                FMT_WEBP,
                80,
                &mut out_ptr,
                &mut out_len,
                &mut out_w,
                &mut out_h,
            )
        };
        assert_eq!(rc, 0);
        assert_eq!((out_w, out_h), (150, 100));
        assert!(!out_ptr.is_null());
        assert!(out_len > 12);
        unsafe { miru_img_free(out_ptr, out_len) };

        // Optional output dimension pointers may be null.
        let mut out_ptr2: *mut u8 = std::ptr::null_mut();
        let mut out_len2: u64 = 0;
        let rc2 = unsafe {
            miru_img_resize(
                input.as_ptr(),
                input.len() as u64,
                150,
                0,
                40_000_000,
                8192,
                FMT_WEBP,
                80,
                &mut out_ptr2,
                &mut out_len2,
                std::ptr::null_mut(),
                std::ptr::null_mut(),
            )
        };
        assert_eq!(rc2, 0);
        unsafe { miru_img_free(out_ptr2, out_len2) };
    }

    #[test]
    fn ffi_rejects_null_zero_and_invalid_lengths() {
        let input = make_png(32, 32, false);
        let mut out_ptr: *mut u8 = std::ptr::null_mut();
        let mut out_len: u64 = 0;

        assert_eq!(parse_ffi_len(0), None);
        assert_eq!(parse_ffi_len(u64::MAX), None);
        assert_eq!(parse_ffi_len((isize::MAX as u64).saturating_add(1)), None);
        assert_eq!(parse_ffi_len(128), Some(128));

        let cases = [
            (std::ptr::null(), input.len() as u64, &mut out_ptr as *mut _, &mut out_len as *mut _),
            (input.as_ptr(), 0, &mut out_ptr as *mut _, &mut out_len as *mut _),
            (input.as_ptr(), u64::MAX, &mut out_ptr as *mut _, &mut out_len as *mut _),
            (
                input.as_ptr(),
                (isize::MAX as u64).saturating_add(1),
                &mut out_ptr as *mut _,
                &mut out_len as *mut _,
            ),
            (input.as_ptr(), input.len() as u64, std::ptr::null_mut(), &mut out_len as *mut _),
            (input.as_ptr(), input.len() as u64, &mut out_ptr as *mut _, std::ptr::null_mut()),
        ];
        for (ptr, len, o_ptr, o_len) in cases {
            let rc = unsafe {
                miru_img_resize(
                    ptr,
                    len,
                    16,
                    16,
                    DEFAULT_MAX_PIXELS,
                    DEFAULT_MAX_DIM,
                    FMT_WEBP,
                    80,
                    o_ptr,
                    o_len,
                    std::ptr::null_mut(),
                    std::ptr::null_mut(),
                )
            };
            assert_eq!(rc, ERR_INVALID_ARGS);
        }

        // Invalid free calls must be safe no-ops.
        let mut dummy = 0u8;
        unsafe {
            miru_img_free(std::ptr::null_mut(), 16);
            miru_img_free(&mut dummy, 0);
            miru_img_free(&mut dummy, u64::MAX);
        }
    }
}
