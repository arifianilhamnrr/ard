//! The subset of moonlight-common-c's `PlatformCrypto.h` that streaming uses, on RustCrypto.
//! Behaviour (including the GCM replay window) follows the upstream OpenSSL implementation.

use std::os::raw::{c_int, c_uchar, c_uint, c_void};

use aes::cipher::{generic_array::GenericArray, BlockDecrypt, KeyInit};
use aes_gcm::aead::consts::{U12, U16};
use aes_gcm::{AeadInPlace, AesGcm, Nonce, Tag};

const ALGORITHM_AES_CBC: c_int = 1;
const ALGORITHM_AES_GCM: c_int = 2;
const FLAG_FINISH: c_int = 0x02;
const FLAG_NO_REPLAY_CHECK: c_int = 0x08;
const WINDOW: u32 = 512;
const WORDS: usize = (WINDOW / 64) as usize;

#[derive(Clone, Default)]
pub struct ReplayWindow {
    seen_any: bool,
    newest: u32,
    bits: [u64; WORDS],
}

impl ReplayWindow {
    pub fn is_replay(&self, seq: u32) -> bool {
        if !self.seen_any {
            return false;
        }
        let ahead = seq.wrapping_sub(self.newest);
        if ahead > 0 && ahead < 0x8000_0000 {
            return false;
        }
        let behind = self.newest.wrapping_sub(seq);
        if behind >= WINDOW {
            return true;
        }
        self.bits[(behind / 64) as usize] & (1 << (behind % 64)) != 0
    }

    pub fn record(&mut self, seq: u32) {
        if !self.seen_any {
            self.seen_any = true;
            self.newest = seq;
            self.bits = [0; WORDS];
            self.bits[0] = 1;
            return;
        }
        let ahead = seq.wrapping_sub(self.newest);
        if ahead > 0 && ahead < 0x8000_0000 {
            self.shift(ahead);
            self.newest = seq;
        } else {
            let behind = self.newest.wrapping_sub(seq);
            if behind < WINDOW {
                self.bits[(behind / 64) as usize] |= 1 << (behind % 64);
            }
        }
    }

    fn shift(&mut self, by: u32) {
        if by >= WINDOW {
            self.bits = [0; WORDS];
        } else {
            let (words, bits) = ((by / 64) as usize, by % 64);
            for i in (0..WORDS).rev() {
                let mut value = 0;
                if i >= words {
                    value = self.bits[i - words] << bits;
                    if bits > 0 && i > words {
                        value |= self.bits[i - words - 1] >> (64 - bits);
                    }
                }
                self.bits[i] = value;
            }
        }
        self.bits[0] |= 1;
    }
}

struct Context {
    windows: Vec<ReplayWindow>,
}

fn gcm_seal(key: &[u8], iv: &[u8], data: &mut [u8], tag: &mut [u8]) -> bool {
    let sealed = match iv.len() {
        12 => AesGcm::<aes::Aes128, U12>::new_from_slice(key)
            .ok()
            .and_then(|c| c.encrypt_in_place_detached(Nonce::from_slice(iv), &[], data).ok()),
        16 => AesGcm::<aes::Aes128, U16>::new_from_slice(key)
            .ok()
            .and_then(|c| c.encrypt_in_place_detached(Nonce::from_slice(iv), &[], data).ok()),
        _ => None,
    };
    match sealed {
        Some(t) if tag.len() <= t.len() => {
            let n = tag.len();
            tag.copy_from_slice(&t[..n]);
            true
        }
        _ => false,
    }
}

fn gcm_open(key: &[u8], iv: &[u8], data: &mut [u8], tag: &[u8]) -> bool {
    if tag.len() != 16 {
        return false;
    }
    let tag = Tag::from_slice(tag);
    match iv.len() {
        12 => AesGcm::<aes::Aes128, U12>::new_from_slice(key)
            .is_ok_and(|c| c.decrypt_in_place_detached(Nonce::from_slice(iv), &[], data, tag).is_ok()),
        16 => AesGcm::<aes::Aes128, U16>::new_from_slice(key)
            .is_ok_and(|c| c.decrypt_in_place_detached(Nonce::from_slice(iv), &[], data, tag).is_ok()),
        _ => false,
    }
}

/// AES-128-CBC decrypt with PKCS#7 removal, in place. Returns the plaintext length.
fn cbc_open(key: &[u8], iv: &[u8], data: &mut [u8]) -> Option<usize> {
    if key.len() != 16 || iv.len() != 16 || data.is_empty() || data.len() % 16 != 0 {
        return None;
    }
    let cipher = aes::Aes128::new(GenericArray::from_slice(key));
    let mut chain = [0u8; 16];
    chain.copy_from_slice(iv);
    for block in data.chunks_exact_mut(16) {
        let mut next = [0u8; 16];
        next.copy_from_slice(block);
        cipher.decrypt_block(GenericArray::from_mut_slice(block));
        for (b, c) in block.iter_mut().zip(chain) {
            *b ^= c;
        }
        chain = next;
    }
    let pad = *data.last()? as usize;
    if pad == 0 || pad > 16 || pad > data.len() || data[data.len() - pad..].iter().any(|&b| b as usize != pad) {
        return None;
    }
    Some(data.len() - pad)
}

#[no_mangle]
pub extern "C" fn PltCreateCryptoContext(replay_windows: c_uchar) -> *mut c_void {
    let ctx = Context {
        windows: vec![ReplayWindow::default(); replay_windows as usize],
    };
    Box::into_raw(Box::new(ctx)).cast()
}

/// # Safety
/// `ctx` must come from [`PltCreateCryptoContext`] and not be used afterwards.
#[no_mangle]
pub unsafe extern "C" fn PltDestroyCryptoContext(ctx: *mut c_void) {
    if !ctx.is_null() {
        drop(Box::from_raw(ctx.cast::<Context>()));
    }
}

/// # Safety
/// Pointers and lengths must describe valid buffers, as moonlight-common-c passes them.
#[no_mangle]
pub unsafe extern "C" fn PltEncryptMessage(
    _ctx: *mut c_void,
    algorithm: c_int,
    _flags: c_int,
    key: *const c_uchar,
    key_len: c_int,
    iv: *const c_uchar,
    iv_len: c_int,
    tag: *mut c_uchar,
    tag_len: c_int,
    input: *const c_uchar,
    input_len: c_int,
    output: *mut c_uchar,
    output_len: *mut c_int,
) -> bool {
    // Only AES-GCM encryption is reachable against Sunshine and modern GameStream hosts.
    if algorithm != ALGORITHM_AES_GCM || input_len < 0 || tag.is_null() {
        return false;
    }
    let key = std::slice::from_raw_parts(key, key_len as usize);
    let iv = std::slice::from_raw_parts(iv, iv_len as usize);
    let tag = std::slice::from_raw_parts_mut(tag, tag_len as usize);
    std::ptr::copy(input, output, input_len as usize);
    let data = std::slice::from_raw_parts_mut(output, input_len as usize);
    if !gcm_seal(key, iv, data, tag) {
        return false;
    }
    *output_len = input_len;
    true
}

/// # Safety
/// Pointers and lengths must describe valid buffers, as moonlight-common-c passes them.
#[no_mangle]
pub unsafe extern "C" fn PltDecryptMessage(
    ctx: *mut c_void,
    algorithm: c_int,
    flags: c_int,
    window: c_uchar,
    sequence: c_uint,
    key: *const c_uchar,
    key_len: c_int,
    iv: *const c_uchar,
    iv_len: c_int,
    tag: *mut c_uchar,
    tag_len: c_int,
    input: *const c_uchar,
    input_len: c_int,
    output: *mut c_uchar,
    output_len: *mut c_int,
) -> bool {
    if ctx.is_null() || input_len < 0 {
        return false;
    }
    let ctx = &mut *ctx.cast::<Context>();
    let replay_checked = algorithm == ALGORITHM_AES_GCM && flags & FLAG_NO_REPLAY_CHECK == 0;
    if replay_checked {
        match ctx.windows.get(window as usize) {
            Some(w) if !w.is_replay(sequence) => {}
            _ => return false,
        }
    }
    let key = std::slice::from_raw_parts(key, key_len as usize);
    let iv = std::slice::from_raw_parts(iv, iv_len as usize);
    // Copy the tag first: it may live inside the buffer we are about to overwrite.
    let mut tag_copy = [0u8; 16];
    let tag_len = (tag_len.max(0) as usize).min(16);
    if tag_len > 0 {
        std::ptr::copy(tag, tag_copy.as_mut_ptr(), tag_len);
    }
    std::ptr::copy(input, output, input_len as usize);
    let data = std::slice::from_raw_parts_mut(output, input_len as usize);

    match algorithm {
        ALGORITHM_AES_GCM => {
            if !gcm_open(key, iv, data, &tag_copy[..tag_len]) {
                return false;
            }
            if replay_checked {
                ctx.windows[window as usize].record(sequence);
            }
            *output_len = input_len;
            true
        }
        ALGORITHM_AES_CBC if flags & FLAG_FINISH != 0 => match cbc_open(key, iv, data) {
            Some(len) => {
                *output_len = len as c_int;
                true
            }
            None => false,
        },
        _ => false,
    }
}

/// # Safety
/// `data` must be valid for `len` bytes.
#[no_mangle]
pub unsafe extern "C" fn PltGenerateRandomData(data: *mut c_uchar, len: c_int) -> bool {
    getrandom::getrandom(std::slice::from_raw_parts_mut(data, len.max(0) as usize)).is_ok()
}

/// # Safety
/// `ptr` must be valid for `len` bytes.
#[no_mangle]
pub unsafe extern "C" fn PltSecureZero(ptr: *mut c_void, len: usize) {
    for i in 0..len {
        std::ptr::write_volatile(ptr.cast::<u8>().add(i), 0);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(s: &str) -> Vec<u8> {
        (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap()).collect()
    }

    #[test]
    fn gcm_matches_the_nist_vector_and_rejects_tampering() {
        // NIST GCM test case 3 (AES-128, 96-bit IV, no AAD).
        let key = hex("feffe9928665731c6d6a8f9467308308");
        let iv = hex("cafebabefacedbaddecaf888");
        let plain = hex("d9313225f88406e5a55909c5aff5269a86a7a9531534f7da2e4c303d8a318a721c3c0c95956809532fcf0e2449a6b525b16aedf5aa0de657ba637b391aafd255");
        let cipher = hex("42831ec2217774244b7221b784d0d49ce3aa212f2c02a4e035c17e2329aca12e21d514b25466931c7d8f6a5aac84aa051ba30b396a0aac973d58e091473f5985");
        let want_tag = hex("4d5c2af327cd64a62cf35abd2ba6fab4");

        let mut data = plain.clone();
        let mut tag = [0u8; 16];
        assert!(gcm_seal(&key, &iv, &mut data, &mut tag));
        assert_eq!((data.clone(), tag.to_vec()), (cipher.clone(), want_tag));
        assert!(gcm_open(&key, &iv, &mut data, &tag));
        assert_eq!(data, plain);

        let mut bad = cipher;
        bad[0] ^= 1;
        assert!(!gcm_open(&key, &iv, &mut bad, &tag));
    }

    #[test]
    fn cbc_strips_pkcs7_padding() {
        use aes::cipher::BlockEncrypt;
        let key = [7u8; 16];
        let iv = [9u8; 16];
        let mut block = *b"opus!\x0b\x0b\x0b\x0b\x0b\x0b\x0b\x0b\x0b\x0b\x0b";
        for (b, v) in block.iter_mut().zip(iv) {
            *b ^= v;
        }
        aes::Aes128::new(GenericArray::from_slice(&key)).encrypt_block(GenericArray::from_mut_slice(&mut block));
        let mut data = block.to_vec();
        assert_eq!(cbc_open(&key, &iv, &mut data), Some(5));
        assert_eq!(&data[..5], b"opus!");
    }

    #[test]
    fn replay_window_accepts_reordering_once() {
        let mut w = ReplayWindow::default();
        for seq in [10, 12, 11, 700] {
            assert!(!w.is_replay(seq), "{seq}");
            w.record(seq);
        }
        assert!(w.is_replay(700));
        assert!(w.is_replay(12), "too old now");
        assert!(!w.is_replay(699));
        assert!(!w.is_replay(701));
    }
}
