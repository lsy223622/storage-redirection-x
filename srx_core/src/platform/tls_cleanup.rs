// 追踪本动态库注册的 pthread_key，并在卸载前释放，避免残留悬空 TLS 析构指针。
use libc::{c_int, c_void, pthread_key_t, pthread_setspecific};
use std::ptr;
use std::sync::atomic::{AtomicU64, Ordering};

const MAX_TRACKED_KEYS: usize = 64;
const EMPTY_SLOT: u64 = 0;
const PRESENT_BIT: u64 = 1u64 << 32;

// Android Bionic 的 pthread_key_t 最高位带 KEY_VALID_FLAG（按 i32 为负数），
// 使用高 32 位标记有效，避免对 key 数值做非负或非零假设。
static TRACKED_KEYS: [AtomicU64; MAX_TRACKED_KEYS] =
    [const { AtomicU64::new(EMPTY_SLOT) }; MAX_TRACKED_KEYS];

unsafe extern "C" {
    fn __real_pthread_key_create(
        key: *mut pthread_key_t,
        destructor: Option<unsafe extern "C" fn(*mut c_void)>,
    ) -> c_int;
    fn __real_pthread_key_delete(key: pthread_key_t) -> c_int;
}

#[inline]
fn encode_key(key: pthread_key_t) -> u64 {
    PRESENT_BIT | (key as u32 as u64)
}

#[inline]
fn decode_key(encoded: u64) -> pthread_key_t {
    (encoded as u32) as pthread_key_t
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn __wrap_pthread_key_create(
    key: *mut pthread_key_t,
    destructor: Option<unsafe extern "C" fn(*mut c_void)>,
) -> c_int {
    let rc = __real_pthread_key_create(key, destructor);
    if rc == 0 && destructor.is_some() && !key.is_null() {
        track_key(*key);
    }
    rc
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn __wrap_pthread_key_delete(key: pthread_key_t) -> c_int {
    untrack_key(key);
    __real_pthread_key_delete(key)
}

fn track_key(key: pthread_key_t) {
    let encoded = encode_key(key);
    for slot in &TRACKED_KEYS {
        if slot.load(Ordering::Acquire) == encoded {
            return;
        }
    }
    for slot in &TRACKED_KEYS {
        if slot
            .compare_exchange(EMPTY_SLOT, encoded, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
        {
            return;
        }
    }
}

fn untrack_key(key: pthread_key_t) {
    let encoded = encode_key(key);
    for slot in &TRACKED_KEYS {
        let _ = slot.compare_exchange(encoded, EMPTY_SLOT, Ordering::AcqRel, Ordering::Acquire);
    }
}

// 幂等释放本动态库注册的全部 TLS key；既在 .fini_array 触发，也供无 .fini_array 卸载器在退出前显式调用。
pub extern "C" fn cleanup_tracked_tls_keys() {
    for slot in &TRACKED_KEYS {
        let encoded = slot.swap(EMPTY_SLOT, Ordering::AcqRel);
        if encoded == EMPTY_SLOT {
            continue;
        }
        let key = decode_key(encoded);
        unsafe {
            let _ = pthread_setspecific(key, ptr::null());
            let _ = __real_pthread_key_delete(key);
        }
    }
}

#[used]
#[unsafe(link_section = ".fini_array")]
static FINI_TLS_KEY_CLEANUP: extern "C" fn() = cleanup_tracked_tls_keys;
