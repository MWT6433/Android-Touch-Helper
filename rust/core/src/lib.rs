//! Platform-independent reference engine. No Android APIs, JNI, I/O or unsafe.
//! A decision is a suggestion only; the Android adapter must validate the live target.
#![forbid(unsafe_code)]

mod java_fold;
pub mod matcher;
pub mod session;
