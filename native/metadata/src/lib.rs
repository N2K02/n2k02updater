//! A strict, bounded UTF-16 JSON structural scanner for public updater metadata.
//! No values, URLs, trust decisions, filesystem or network requests originate here.
//! For a feed array, only object spans are returned, in original order. Android
//! continues to interpret each record and enforce all existing identity checks.
#![cfg_attr(not(test), no_std)]
#![deny(unsafe_op_in_unsafe_fn)]
use core::ffi::c_void;

const MAX_CHARS: usize = 8 * 1024 * 1024;
const MAX_RECORDS: usize = 100;
const MAX_DEPTH: usize = 32;
const MAX_MEMBERS: usize = 512;
const MAX_VALUES: usize = 100_000;
const OUTPUT_BYTES: usize = MAX_RECORDS * 8;

struct Scanner<'a> {
    text: &'a [u16],
    pos: usize,
    nodes: usize,
}
impl Scanner<'_> {
    fn peek(&self) -> Option<u16> {
        self.text.get(self.pos).copied()
    }
    fn take(&mut self, c: u8) -> bool {
        if self.peek() == Some(u16::from(c)) {
            self.pos += 1;
            true
        } else {
            false
        }
    }
    fn whitespace(&mut self) {
        while matches!(self.peek(), Some(9 | 10 | 13 | 32)) {
            self.pos += 1;
        }
    }
    fn digit(&self) -> bool {
        matches!(self.peek(), Some(48..=57))
    }
    fn digits(&mut self) -> Option<()> {
        if !self.digit() {
            return None;
        }
        while self.digit() {
            self.pos += 1;
        }
        Some(())
    }
    fn literal(&mut self, value: &[u8]) -> Option<()> {
        for &c in value {
            if !self.take(c) {
                return None;
            }
        }
        Some(())
    }
    fn number(&mut self) -> Option<()> {
        self.take(b'-');
        if self.take(b'0') {
            if self.digit() {
                return None;
            }
        } else {
            self.digits()?;
        }
        if self.take(b'.') {
            self.digits()?;
        }
        if self.take(b'e') || self.take(b'E') {
            if !self.take(b'+') {
                self.take(b'-');
            }
            self.digits()?;
        }
        Some(())
    }
    fn string(&mut self) -> Option<()> {
        if !self.take(b'"') {
            return None;
        }
        while let Some(c) = self.peek() {
            self.pos += 1;
            match c {
                34 => return Some(()),
                0..=31 => return None,
                92 => {
                    let escaped = self.peek()?;
                    self.pos += 1;
                    if escaped == 117 {
                        for _ in 0..4 {
                            match self.peek()? {
                                48..=57 | 65..=70 | 97..=102 => self.pos += 1,
                                _ => return None,
                            }
                        }
                    } else if !matches!(escaped, 34 | 47 | 92 | 98 | 102 | 110 | 114 | 116) {
                        return None;
                    }
                }
                // Reject raw lone surrogates. Escaped code units are syntactically
                // JSON; org.json still owns decoding of those sequences.
                0xd800..=0xdbff => match self.peek()? {
                    0xdc00..=0xdfff => self.pos += 1,
                    _ => return None,
                },
                0xdc00..=0xdfff => return None,
                _ => {}
            }
        }
        None
    }
    fn value(&mut self, depth: usize) -> Option<()> {
        if depth > MAX_DEPTH || self.nodes >= MAX_VALUES {
            return None;
        }
        self.nodes += 1;
        self.whitespace();
        match self.peek()? {
            123 => self.container(true, depth),
            91 => self.container(false, depth),
            34 => self.string(),
            116 => self.literal(b"true"),
            102 => self.literal(b"false"),
            110 => self.literal(b"null"),
            45 | 48..=57 => self.number(),
            _ => None,
        }
    }
    fn container(&mut self, object: bool, depth: usize) -> Option<()> {
        let (open, close) = if object { (b'{', b'}') } else { (b'[', b']') };
        if !self.take(open) {
            return None;
        }
        self.whitespace();
        if self.take(close) {
            return Some(());
        }
        for _ in 0..MAX_MEMBERS {
            if object {
                self.whitespace();
                self.string()?;
                self.whitespace();
                if !self.take(b':') {
                    return None;
                }
            }
            self.value(depth + 1)?;
            self.whitespace();
            if self.take(close) {
                return Some(());
            }
            if !self.take(b',') {
                return None;
            }
        }
        None
    }
}

fn scan(input: &[u16], array: bool, spans: &mut [u32; MAX_RECORDS * 2]) -> Option<usize> {
    if input.len() > MAX_CHARS {
        return None;
    }
    let mut p = Scanner {
        text: input,
        pos: 0,
        nodes: 0,
    };
    p.whitespace();
    let mut count = 0;
    if array {
        if !p.take(b'[') {
            return None;
        }
        p.nodes = 1;
        p.whitespace();
        if !p.take(b']') {
            let mut closed = false;
            for _ in 0..MAX_RECORDS {
                p.whitespace();
                let start = p.pos;
                let object = p.peek() == Some(123);
                p.value(2)?;
                if object {
                    spans[count * 2] = start as u32;
                    spans[count * 2 + 1] = p.pos as u32;
                    count += 1;
                }
                p.whitespace();
                if p.take(b']') {
                    closed = true;
                    break;
                }
                if !p.take(b',') {
                    return None;
                }
            }
            if !closed {
                return None;
            }
        }
    } else {
        if p.peek() != Some(123) {
            return None;
        }
        p.value(1)?;
    }
    p.whitespace();
    (p.pos == input.len()).then_some(count)
}

/// JNI uses the documented GetStringLength/Chars/ReleaseStringChars
/// (164/165/166) and GetDirectBufferAddress/Capacity (230/231) entries.
/// Result: number of spans (0 for object), -1 malformed/capped, -2 unavailable.
/// # Safety
/// A JVM calls this private signature with a valid JNIEnv, immutable jstring,
/// and caller-owned, synchronous direct ByteBuffer; no pointer or reference is
/// retained. A borrowed string is always released before returning. All bounds
/// and capacity checks precede slice construction and output writes.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_n2k02_updater_NativeMetadataScanner_nativeScan(
    env: *mut *const *const c_void,
    _class: *mut c_void,
    input: *mut c_void,
    array: i32,
    output: *mut c_void,
) -> i32 {
    if env.is_null() || input.is_null() || output.is_null() || !(0..=1).contains(&array) {
        return -2;
    }
    unsafe {
        let table = *env;
        if table.is_null() {
            return -2;
        }
        let slots = [
            *table.add(164),
            *table.add(165),
            *table.add(166),
            *table.add(230),
            *table.add(231),
        ];
        if slots.iter().any(|p| p.is_null()) {
            return -2;
        }
        type Env = *mut *const *const c_void;
        type Len = unsafe extern "system" fn(Env, *mut c_void) -> i32;
        type Borrow = unsafe extern "system" fn(Env, *mut c_void, *mut u8) -> *const u16;
        type Release = unsafe extern "system" fn(Env, *mut c_void, *const u16);
        type Addr = unsafe extern "system" fn(Env, *mut c_void) -> *mut u8;
        type Cap = unsafe extern "system" fn(Env, *mut c_void) -> i64;
        let len: Len = core::mem::transmute(slots[0]);
        let borrow: Borrow = core::mem::transmute(slots[1]);
        let release: Release = core::mem::transmute(slots[2]);
        let addr: Addr = core::mem::transmute(slots[3]);
        let cap: Cap = core::mem::transmute(slots[4]);
        let size = len(env, input);
        if size < 0 || size as usize > MAX_CHARS {
            return -1;
        }
        if cap(env, output) < OUTPUT_BYTES as i64 {
            return -2;
        }
        let out = addr(env, output);
        if out.is_null() {
            return -2;
        }
        let chars = borrow(env, input, core::ptr::null_mut());
        if chars.is_null() {
            // VM may already have a pending OOM; do not clear it.
            return -2;
        }
        let mut spans = [0; MAX_RECORDS * 2];
        let result = scan(
            core::slice::from_raw_parts(chars, size as usize),
            array != 0,
            &mut spans,
        );
        release(env, input, chars);
        if let Some(count) = result {
            let buffer = core::slice::from_raw_parts_mut(out, OUTPUT_BYTES);
            for (i, span) in spans.iter().take(count * 2).enumerate() {
                buffer[i * 4..i * 4 + 4].copy_from_slice(&span.to_le_bytes());
            }
            count as i32
        } else {
            -1
        }
    }
}

#[cfg(not(test))]
#[link(name = "c")]
extern "C" {
    fn abort() -> !;
}
#[cfg(not(test))]
#[panic_handler]
fn panic(_info: &core::panic::PanicInfo<'_>) -> ! {
    unsafe { abort() }
}

// A permission readback is only a preflight. Android enforces the actual install.
fn install_ready(uid: i32, version: i32, permission: i32, same_live_session: i32) -> bool {
    uid == 2000 && version >= 13 && permission == 0 && same_live_session == 1
}

#[no_mangle]
pub extern "system" fn Java_dev_n2k02_updater_NativeMetadataScanner_nativeInstallReady(
    _env: *mut c_void,
    _class: *mut c_void,
    uid: i32,
    version: i32,
    permission: i32,
    same_live_session: i32,
) -> i32 {
    i32::from(install_ready(uid, version, permission, same_live_session))
}

#[test]
fn install_requires_same_shell_session_and_positive_permission_readback() {
    assert!(install_ready(2000, 13, 0, 1));
    assert!(!install_ready(0, 13, 0, 1));
    assert!(!install_ready(2000, 12, 0, 1));
    for invalid in [-1, 1, i32::MAX] {
        assert!(!install_ready(2000, 14, invalid, 1));
    }
    for invalid in [-1, 0, 2] {
        assert!(!install_ready(2000, 14, 0, invalid));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn check(text: &str, array: bool) -> Option<Vec<String>> {
        let utf: Vec<_> = text.encode_utf16().collect();
        let mut spans = [0; MAX_RECORDS * 2];
        let count = scan(&utf, array, &mut spans)?;
        Some(
            (0..count)
                .map(|i| {
                    String::from_utf16(&utf[spans[i * 2] as usize..spans[i * 2 + 1] as usize])
                        .unwrap()
                })
                .collect(),
        )
    }
    #[test]
    fn exact_spans_only_objects_in_source_order() {
        assert_eq!(
            check(
                r#" [null, {"a":"😀,{}[]\uD800"}, 3.2e-2, {"B":[{}]} ] "#,
                true
            )
            .unwrap(),
            vec![r#"{"a":"😀,{}[]\uD800"}"#, r#"{"B":[{}]}"#]
        );
        assert_eq!(check("{}", false), Some(vec![]));
        assert_eq!(check("[]", true), Some(vec![]));
    }
    #[test]
    fn malformed_and_truncated_rejected() {
        for x in [
            "[{},]",
            "[{]",
            "[00]",
            "[1.]",
            "[-]",
            "[1e]",
            "[tru]",
            "[\"\\x\"]",
            "[\"\\u12z4\"]",
            "[\"\n\"]",
            "[{}]x",
            "[{'a':1}]",
            "[{\"a\":1,}]",
            "[[1 2]]",
        ] {
            assert_eq!(check(x, true), None, "{x:?}");
        }
        let valid = r#"[{"é":"😀 \uD800","a":[null,true,1.3e+9]}]"#;
        for i in 0..valid.len() {
            if valid.is_char_boundary(i) {
                assert_eq!(check(&valid[..i], true), None);
            }
        }
    }
    #[test]
    fn exact_caps_for_records_members_depth_and_input() {
        assert!(check(&format!("[{}]", vec!["0"; 100].join(",")), true).is_some());
        assert!(check(&format!("[{}]", vec!["0"; 101].join(",")), true).is_none());
        assert!(check(&format!("{{\"x\":[{}]}}", vec!["0"; 512].join(",")), false).is_some());
        assert!(check(&format!("{{\"x\":[{}]}}", vec!["0"; 513].join(",")), false).is_none());
        assert!(check(&format!("{}0{}", "[".repeat(32), "]".repeat(32)), true).is_none());
        assert!(scan(&vec![32; MAX_CHARS + 1], false, &mut [0; MAX_RECORDS * 2]).is_none());
        assert!(scan(&[91, 34, 0xd800, 34, 93], true, &mut [0; MAX_RECORDS * 2]).is_none());
    }
    #[test]
    fn malformed_input_fuzz_has_no_panic() {
        let mut rng = 0xcafebabeu32;
        for n in 0..4096 {
            let v = (0..n % 100)
                .map(|_| {
                    rng ^= rng << 13;
                    rng ^= rng >> 17;
                    rng ^= rng << 5;
                    (rng & 0xffff) as u16
                })
                .collect::<Vec<_>>();
            let _ = scan(&v, true, &mut [0; MAX_RECORDS * 2]);
        }
    }
}

// Exact ASCII Content-Range grammar used by the managed legacy APK resume path.
// No network or file operation is authorized here. Final digest/package/signer
// verification remains independent.
fn resume_range(
    text: &[u16],
    offset: i64,
    status: i32,
    expected: i64,
    cap: i64,
) -> Option<[i64; 3]> {
    if offset <= 0 || status != 206 || cap <= 0 || expected < -1 || text.len() > 128 {
        return None;
    }
    let mut p = Scanner {
        text,
        pos: 0,
        nodes: 0,
    };
    p.literal(b"bytes ")?;
    fn integer(p: &mut Scanner<'_>) -> Option<i64> {
        let mut n = 0i64;
        if !p.digit() {
            return None;
        }
        while let Some(c @ 48..=57) = p.peek() {
            n = n.checked_mul(10)?.checked_add(i64::from(c - 48))?;
            p.pos += 1;
        }
        Some(n)
    }
    let start = integer(&mut p)?;
    if !p.take(b'-') {
        return None;
    }
    let end = integer(&mut p)?;
    if !p.take(b'/') {
        return None;
    }
    let total = integer(&mut p)?;
    (p.pos == text.len()
        && start == offset
        && end >= start
        && total > end
        && total <= cap
        && (expected == -1 || expected == total))
        .then_some([start, end, total])
}

/// -2: unavailable or oversized for the native path, -1: invalid, 0: valid.
/// # Safety
/// Private JNI call: live JVM references and a synchronous caller-owned direct
/// buffer. Copy at most 128 UTF-16 units; never retain VM references or pointers.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_n2k02_updater_NativeMetadataScanner_nativeResumeRange(
    env: *mut *const *const c_void,
    _class: *mut c_void,
    input: *mut c_void,
    offset: i64,
    status: i32,
    expected: i64,
    cap: i64,
    output: *mut c_void,
) -> i32 {
    if env.is_null() || input.is_null() || output.is_null() {
        return -2;
    }
    unsafe {
        let table = *env;
        if table.is_null() {
            return -2;
        }
        let slots = [
            *table.add(164),
            *table.add(220),
            *table.add(230),
            *table.add(231),
            *table.add(228),
        ];
        if slots.iter().any(|p| p.is_null()) {
            return -2;
        }
        type Env = *mut *const *const c_void;
        type Len = unsafe extern "system" fn(Env, *mut c_void) -> i32;
        type Region = unsafe extern "system" fn(Env, *mut c_void, i32, i32, *mut u16);
        type Addr = unsafe extern "system" fn(Env, *mut c_void) -> *mut u8;
        type Cap = unsafe extern "system" fn(Env, *mut c_void) -> i64;
        type Exception = unsafe extern "system" fn(Env) -> u8;
        let len: Len = core::mem::transmute(slots[0]);
        let region: Region = core::mem::transmute(slots[1]);
        let addr: Addr = core::mem::transmute(slots[2]);
        let capacity: Cap = core::mem::transmute(slots[3]);
        let exception: Exception = core::mem::transmute(slots[4]);
        let n = len(env, input);
        if !(0..=128).contains(&n) || capacity(env, output) < 24 {
            return -2;
        }
        let out = addr(env, output);
        if out.is_null() {
            return -2;
        }
        let mut text = [0u16; 128];
        if n > 0 {
            region(env, input, 0, n, text.as_mut_ptr());
            if exception(env) != 0 {
                return -2;
            }
        }
        let Some(values) = resume_range(&text[..n as usize], offset, status, expected, cap) else {
            return -1;
        };
        let buffer = core::slice::from_raw_parts_mut(out, 24);
        for (i, value) in values.iter().enumerate() {
            buffer[i * 8..i * 8 + 8].copy_from_slice(&value.to_le_bytes());
        }
        0
    }
}

#[cfg(test)]
mod resume_tests {
    use super::*;
    fn check(s: &str, offset: i64, expected: i64) -> Option<[i64; 3]> {
        resume_range(
            &s.encode_utf16().collect::<Vec<_>>(),
            offset,
            206,
            expected,
            1_073_741_824,
        )
    }
    #[test]
    fn exact_and_leading_zero_ranges() {
        assert_eq!(
            check("bytes 4096-8191/16384", 4096, -1),
            Some([4096, 8191, 16384])
        );
        assert_eq!(check("bytes 0001-0001/0002", 1, 2), Some([1, 1, 2]));
        assert_eq!(
            check("bytes 1-1073741823/1073741824", 1, -1),
            Some([1, 1073741823, 1073741824])
        );
        assert_eq!(check("bytes 1-1/2", 1, 3), None);
    }
    #[test]
    fn rejects_malformed_overflow_and_mismatched_bounds() {
        for x in [
            "bytes 1-0/2",
            "bytes 1-2/2",
            "bytes 0-1/2",
            "bytes 1-1/1073741825",
            "bytes 1-1/9223372036854775808",
            "bytes 1-1/*",
            "bytes 1-1/2 ",
            "Bytes 1-1/2",
            "bytes ١-1/2",
            "bytes +1-1/2",
            "bytes 1--1/2",
            "bytes 1-1/2\n",
        ] {
            assert_eq!(check(x, 1, -1), None, "{x}");
        }
        assert_eq!(resume_range(&[], 1, 200, -1, 100), None);
    }
}
