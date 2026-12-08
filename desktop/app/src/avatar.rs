//! The account's picture, made ready for the 52 px circle.

use image::{ImageFormat, ImageReader, Limits, imageops::FilterType};
use std::io::Cursor;

/// The side of the decoded picture: twice the 52 px circle.
pub const SIDE: u32 = 104;

/// A JPEG or PNG (by content) centre-cropped to a square and scaled to [SIDE], as RGBA. `None` on any error, or
/// when either side is over 4096 (checked from the header, before anything is decoded).
pub fn decode(bytes: &[u8]) -> Option<(u32, Vec<u8>)> {
    let mut reader = ImageReader::new(Cursor::new(bytes))
        .with_guessed_format()
        .ok()?;
    if !matches!(reader.format(), Some(ImageFormat::Png | ImageFormat::Jpeg)) {
        return None;
    }
    let mut limits = Limits::default();
    limits.max_image_width = Some(4096);
    limits.max_image_height = Some(4096);
    reader.limits(limits);
    let img = reader.decode().ok()?;
    let side = img.width().min(img.height());
    let square = img.crop_imm(
        (img.width() - side) / 2,
        (img.height() - side) / 2,
        side,
        side,
    );
    let out = square.resize_exact(SIDE, SIDE, FilterType::Triangle);
    Some((SIDE, out.to_rgba8().into_raw()))
}
