// 追踪本动态库注册的 pthread_key，并在 dlclose（.fini_array）前释放，避免悬空 TLS 析构指针。
use libc::{c_int, c_void, pthread_key_t, pthread_setspecific};
use std::ptr;
use std::sync::atomic::{AtomicI32, Ordering};

const MAX_TRACKED_KEYS: usize = 64;
const EMPTY_SLOT: i32 = -1;

static TRACKED_KEYS: [AtomicI32; MAX_TRACKED_KEYS] =
    [const { AtomicI32::new(EMPTY_SLOT) }; MAX_TRACKED_KEYS];

unsafe extern "C" {
    fn __real_pthread_key_create(
        key: *mut pthread_key_t,
        destructor: Option<unsafe extern "C" fn(*mut c_void)>,
    ) -> c_int;
    fn __real_pthread_key_delete(key: pthread_key_t) -> c_int;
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

fn track_key(raw_key: i32) {
    if raw_key < 0 {
        return;
    }
    for slot in &TRACKED_KEYS {
        if slot.load(Ordering::Acquire) == raw_key {
            return;
        }
    }
    for slot in &TRACKED_KEYS {
        if slot
            .compare_exchange(EMPTY_SLOT, raw_key, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
        {
            return;
        }
    }
}

fn untrack_key(raw_key: i32) {
    if raw_key < 0 {
        return;
    }
    for slot in &TRACKED_KEYS {
        let _ = slot.compare_exchange(raw_key, EMPTY_SLOT, Ordering::AcqRel, Ordering::Acquire);
    }
}

// 幂等释放本动态库注册的全部 TLS key；既在 .fini_array 触发，也供无 .fini_array 卸载器在退出前显式调用。
pub extern "C" fn cleanup_tracked_tls_keys() {
    for slot in &TRACKED_KEYS {
        let key = slot.swap(EMPTY_SLOT, Ordering::AcqRel);
        if key < 0 {
            continue;
        }
        unsafe {
            let _ = pthread_setspecific(key, ptr::null());
            let _ = __real_pthread_key_delete(key);
        }
    }
}

#[used]
#[unsafe(link_section = ".fini_array")]
static FINI_TLS_KEY_CLEANUP: extern "C" fn() = cleanup_tracked_tls_keys;
