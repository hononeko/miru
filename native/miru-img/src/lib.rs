use fast_image_resize::{
    FilterType, PixelType, ResizeAlg, ResizeOptions, Resizer, images::Image as FirImage,
};
use image::{DynamicImage, ImageDecoder, ImageReader, Limits};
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

const MAX_ALLOC_HEADROOM_BYTES: u64 = 16 * 1024 * 1024;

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

    let mut reader = ImageReader::new(Cursor::new(input))
        .with_guessed_format()
        .map_err(|_| ERR_UNSUPPORTED_OR_CORRUPT)?;
    if reader.format().is_none() {
        return Err(ERR_UNSUPPORTED_OR_CORRUPT);
    }

    // Set strict allocation and dimension bounds BEFORE creating the decoder so malformed headers
    // or decompression bombs are rejected without allocating large pixel buffers.
    let mut limits = Limits::default();
    limits.max_image_width = Some(max_input_dim);
    limits.max_image_height = Some(max_input_dim);
    limits.max_alloc = Some(
        max_input_pixels
            .saturating_mul(4)
            .saturating_add(MAX_ALLOC_HEADROOM_BYTES),
    );
    reader.limits(limits);

    let mut decoder = reader.into_decoder().map_err(|err| match err {
        image::ImageError::Limits(_) => ERR_DIMENSIONS_EXCEEDED,
        _ => ERR_UNSUPPORTED_OR_CORRUPT,
    })?;

    let (raw_w, raw_h) = decoder.dimensions();
    if raw_w == 0 || raw_h == 0 || raw_w > max_input_dim || raw_h > max_input_dim {
        return Err(ERR_DIMENSIONS_EXCEEDED);
    }
    if (raw_w as u64).saturating_mul(raw_h as u64) > max_input_pixels {
        return Err(ERR_DIMENSIONS_EXCEEDED);
    }

    let orientation = decoder
        .orientation()
        .unwrap_or(image::metadata::Orientation::NoTransforms);
    let mut img = DynamicImage::from_decoder(decoder).map_err(|err| match err {
        image::ImageError::Limits(_) => ERR_DIMENSIONS_EXCEEDED,
        _ => ERR_DECODE_FAILED,
    })?;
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
/// On success (`0`), caller owns `*out_ptr` of length `*out_len` and MUST release it via `miru_img_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn miru_img_resize(
    in_ptr: *const u8,
    in_len: usize,
    max_width: u32,
    max_height: u32,
    max_input_pixels: u64,
    max_input_dim: u32,
    out_format: u8,
    quality: u8,
    out_ptr: *mut *mut u8,
    out_len: *mut usize,
    out_w: *mut u32,
    out_h: *mut u32,
) -> i32 {
    if in_ptr.is_null() || in_len == 0 || out_ptr.is_null() || out_len.is_null() {
        return ERR_INVALID_ARGS;
    }
    panic::catch_unwind(AssertUnwindSafe(|| {
        let input = unsafe { slice::from_raw_parts(in_ptr, in_len) };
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
                let mut boxed = bytes.into_boxed_slice();
                let len = boxed.len();
                let ptr = boxed.as_mut_ptr();
                std::mem::forget(boxed);
                unsafe {
                    *out_ptr = ptr;
                    *out_len = len;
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
#[unsafe(no_mangle)]
pub unsafe extern "C" fn miru_img_free(ptr: *mut u8, len: usize) {
    if !ptr.is_null() && len > 0 {
        let _ = panic::catch_unwind(AssertUnwindSafe(|| unsafe {
            drop(Box::from_raw(slice::from_raw_parts_mut(ptr, len)));
        }));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{ImageFormat, RgbImage, RgbaImage};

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
    fn rejects_pixel_bomb_before_allocating() {
        let input = make_png(500, 500, false);
        let err = process_image(&input, 160, 0, 10_000, 8192, FMT_WEBP, 80).unwrap_err();
        assert_eq!(err, ERR_DIMENSIONS_EXCEEDED);

        let err_dim = process_image(&input, 160, 0, 40_000_000, 400, FMT_WEBP, 80).unwrap_err();
        assert_eq!(err_dim, ERR_DIMENSIONS_EXCEEDED);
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
    }

    #[test]
    fn ffi_roundtrip_allocates_and_frees_cleanly() {
        let input = make_png(300, 200, false);
        let mut out_ptr: *mut u8 = std::ptr::null_mut();
        let mut out_len: usize = 0;
        let mut out_w: u32 = 0;
        let mut out_h: u32 = 0;
        let rc = unsafe {
            miru_img_resize(
                input.as_ptr(),
                input.len(),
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
    }
}
