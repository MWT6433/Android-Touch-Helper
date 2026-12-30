#![deny(unsafe_code)]
mod protocol;

use jni::{
    objects::{JByteArray, JClass},
    sys::{jboolean, jbyteArray, jint, jlong},
    JNIEnv,
};
use protocol::{CompiledRules, ABI, MAX_BYTES};
use touchhelper_core::session::Engine;

struct Entry {
    rules: CompiledRules,
    engine: Mutex<Engine>,
}
use std::{
    collections::HashMap,
    panic::{catch_unwind, AssertUnwindSafe},
    ptr,
    sync::{Arc, Mutex, OnceLock},
};

const MAX_HANDLES: usize = 32;

struct Registry {
    next: i64,
    rules: HashMap<i64, Arc<Entry>>,
}

impl Default for Registry {
    fn default() -> Self {
        Self {
            next: 1,
            rules: HashMap::new(),
        }
    }
}

impl Registry {
    fn insert(&mut self, rules: CompiledRules) -> Option<i64> {
        if self.rules.len() >= MAX_HANDLES {
            return None;
        }
        let id = self.next;
        self.next = self.next.checked_add(1)?;
        self.rules.insert(
            id,
            Arc::new(Entry {
                rules,
                engine: Mutex::new(Engine::default()),
            }),
        );
        Some(id)
    }
}

fn registry() -> &'static Mutex<Registry> {
    static REGISTRY: OnceLock<Mutex<Registry>> = OnceLock::new();
    REGISTRY.get_or_init(|| Mutex::new(Registry::default()))
}

fn input(env: &JNIEnv<'_>, bytes: &JByteArray<'_>) -> Option<Vec<u8>> {
    if bytes.is_null() || usize::try_from(env.get_array_length(bytes).ok()?).ok()? > MAX_BYTES {
        return None;
    }
    env.convert_byte_array(bytes).ok()
}

fn guarded<T>(fallback: T, body: impl FnOnce() -> Option<T>) -> T {
    catch_unwind(AssertUnwindSafe(body))
        .ok()
        .flatten()
        .unwrap_or(fallback)
}

// JNI symbols must remain exported with exact names. No raw JNI object operations are used.
#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_com_zfdang_touchhelper_RustNativeBridge_nativeAbi(
    _: JNIEnv<'_>,
    _: JClass<'_>,
) -> jint {
    ABI
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_com_zfdang_touchhelper_RustNativeBridge_nativeCreate(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    bytes: JByteArray<'_>,
) -> jlong {
    guarded(0, || {
        let input = input(&env, &bytes)?;
        let rules = protocol::compile(&input).ok()?;
        registry().lock().ok()?.insert(rules)
    })
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_com_zfdang_touchhelper_RustNativeBridge_nativeEvaluate(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    bytes: JByteArray<'_>,
) -> jbyteArray {
    guarded(ptr::null_mut(), || {
        let rules = registry().lock().ok()?.rules.get(&handle)?.clone();
        let input = input(&env, &bytes)?;
        let reply = protocol::evaluate(&rules.rules, &input).ok()?;
        Some(env.byte_array_from_slice(&reply).ok()?.into_raw())
    })
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_com_zfdang_touchhelper_RustNativeBridge_nativeSession(
    env: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
    bytes: JByteArray<'_>,
) -> jbyteArray {
    guarded(ptr::null_mut(), || {
        let entry = registry().lock().ok()?.rules.get(&handle)?.clone();
        let input = input(&env, &bytes)?;
        let mut engine = entry.engine.lock().ok()?;
        let reply = protocol::session(&entry.rules, &mut engine, &input).ok()?;
        Some(env.byte_array_from_slice(&reply).ok()?.into_raw())
    })
}

#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_com_zfdang_touchhelper_RustNativeBridge_nativeClose(
    _: JNIEnv<'_>,
    _: JClass<'_>,
    handle: jlong,
) -> jboolean {
    guarded(0, || {
        Some(u8::from(
            registry().lock().ok()?.rules.remove(&handle).is_some(),
        ))
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn handles_are_bounded_monotonic_and_in_flight_arc_is_safe() {
        let bytes: Vec<u8> = [0x33524854_i32, ABI, 1, 0, -1, 0, 0]
            .into_iter()
            .flat_map(i32::to_le_bytes)
            .collect();
        let mut r = Registry::default();
        for id in 1..=MAX_HANDLES {
            assert_eq!(
                r.insert(protocol::compile(&bytes).unwrap()),
                Some(id as i64)
            );
        }
        assert_eq!(r.insert(protocol::compile(&bytes).unwrap()), None);
        let in_flight = r.rules.get(&1).unwrap().clone();
        assert!(r.rules.remove(&1).is_some());
        assert!(r.rules.remove(&1).is_none());
        assert_eq!(
            r.insert(protocol::compile(&bytes).unwrap()),
            Some(MAX_HANDLES as i64 + 1)
        );
        let batch: Vec<u8> = [0x33524854_i32, ABI, 2, 0]
            .into_iter()
            .flat_map(i32::to_le_bytes)
            .collect();
        assert!(protocol::evaluate(&in_flight.rules, &batch).is_ok());
    }
    #[test]
    fn catches_panic_and_uses_fallback() {
        assert_eq!(guarded(42, || panic!("synthetic panic")), 42);
    }
}
