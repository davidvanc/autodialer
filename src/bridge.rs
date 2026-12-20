//! De brug met Kotlin (`Native.kt`): één tekst erin, één tekst eruit, allebei JSON.

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::PathBuf;
use std::sync::Mutex;

use chrono::Local;
use jni::objects::{JObject, JString};
use jni::sys::jstring;
use jni::JNIEnv;

use crate::app::App;

static APP: Mutex<Option<App>> = Mutex::new(None);

fn answer(path: String, request: String) -> String {
    let path = PathBuf::from(path);
    let mut slot = APP.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    if slot.as_ref().is_none_or(|app| app.path() != path) {
        *slot = Some(App::open(path, Local::now()));
    }
    slot.as_mut().expect("net gezet").request(&request, Local::now())
}

/// `Native.send(bestand, vraag)`: zie `app::Command` en `app::Reply`.
#[no_mangle]
pub extern "system" fn Java_be_dhaeyer_autodialer_Native_send<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
    request: JString<'local>,
) -> jstring {
    let path = env.get_string(&path).map(String::from);
    let request = env.get_string(&request).map(String::from);
    let (Ok(path), Ok(request)) = (path, request) else {
        return std::ptr::null_mut();
    };
    // Een paniek mag niet door de JVM heen: dan liever geen antwoord.
    match catch_unwind(AssertUnwindSafe(|| answer(path, request))) {
        Ok(reply) => env.new_string(reply).map(JString::into_raw).unwrap_or(std::ptr::null_mut()),
        Err(_) => std::ptr::null_mut(),
    }
}
