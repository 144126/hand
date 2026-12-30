//! What Kotlin cannot do by itself: speak with Phonon on the phone, and give Claude Code a terminal to listen from.
use jni::JNIEnv;
use jni::objects::{JClass, JObject, JObjectArray, JString, JValue};
use jni::sys::{jboolean, jint, jlong, jlongArray};
use ptts::checkpoint::{Checkpoint, ResolveOptions};
use ptts::preprocess::Lang;
use ptts::synth::{DeviceKind, Quant, Session, SpeechOptions, Synth};
use std::ffi::CString;
use std::panic::{AssertUnwindSafe, catch_unwind};

struct Mouth { synth: Synth, voice: String, ready: Option<Session> }

fn guard<T>(env: &mut JNIEnv, or: T, f: impl FnOnce(&mut JNIEnv) -> Result<T, String>) -> T {
    match catch_unwind(AssertUnwindSafe(|| f(env))) {
        Ok(Ok(v)) => v,
        bad => {
            let why = match bad { Ok(Err(e)) => e, _ => "the voice stumbled".into() };
            if !env.exception_check().unwrap_or(false) { let _ = env.throw_new("java/io/IOException", why); }
            or
        }
    }
}
fn s<E: std::fmt::Display>(e: E) -> String { e.to_string() }

/// dir: where the model's files are. Takes a moment, so it is kept.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_red9_hand_Native_open(mut env: JNIEnv, _: JClass, dir: JString) -> jlong {
    guard(&mut env, 0, |env| {
        let dir: String = env.get_string(&dir).map_err(s)?.into();
        let c = Checkpoint::resolve(&dir, ResolveOptions { quant: Quant::Q80, weights: None }).map_err(s)?;
        let mut synth = c.builder(Lang::En).device(DeviceKind::Cpu).build().map_err(s)?;
        c.register_voices(&mut synth);
        Ok(Box::into_raw(Box::new(Mouth { synth, voice: String::new(), ready: None })) as jlong)
    })
}

/// Speaks into sink.got(bytes): 24 kHz, 16 bit, as it is made. It stops when got answers false.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_red9_hand_Native_say(mut env: JNIEnv, _: JClass, h: jlong, voice: JString, text: JString, sink: JObject) {
    guard(&mut env, (), |env| {
        let m = unsafe { &mut *(h as *mut Mouth) };
        let voice: String = env.get_string(&voice).map_err(s)?.into();
        let text: String = env.get_string(&text).map_err(s)?.into();
        if m.voice != voice || m.ready.is_none() {
            let o = SpeechOptions::default().voice(voice.clone());
            m.ready = Some(m.synth.session_default(&o).map_err(s)?); m.voice = voice;
        }
        if text.is_empty() { return Ok(()); } // only getting ready
        for pcm in m.ready.as_ref().unwrap().stream(&text).map_err(s)? {
            let b: Vec<u8> = pcm.map_err(s)?.iter().flat_map(|x| ((x.clamp(-1.0, 1.0) * 32767.0) as i16).to_le_bytes()).collect();
            if b.is_empty() { continue; }
            let a = env.byte_array_from_slice(&b).map_err(s)?;
            let go = env.call_method(&sink, "got", "([B)Z", &[JValue::Object(&a)]).and_then(|v| v.z()).map_err(s)?;
            env.delete_local_ref(a).map_err(s)?;
            if !go { break; }
        }
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_red9_hand_Native_close(_: JNIEnv, _: JClass, h: jlong) {
    if h != 0 { drop(unsafe { Box::from_raw(h as *mut Mouth) }); }
}

fn strings(env: &mut JNIEnv, a: &JObjectArray) -> Result<Vec<CString>, String> {
    (0..env.get_array_length(a).map_err(s)?).map(|i| {
        let o: JString = env.get_object_array_element(a, i).map_err(s)?.into();
        let t: String = env.get_string(&o).map_err(s)?.into();
        CString::new(t).map_err(s)
    }).collect()
}

/// Starts a program in a terminal of its own, one very wide line per line. Gives [its number, the terminal].
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_red9_hand_Native_terminal(mut env: JNIEnv, _: JClass, args: JObjectArray, vars: JObjectArray, dir: JString) -> jlongArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let (args, vars) = (strings(env, &args)?, strings(env, &vars)?);
        let dir = CString::new(String::from(env.get_string(&dir).map_err(s)?)).map_err(s)?;
        // everything the child needs is ready before the split: between fork and exec it may not ask for memory
        let point = |v: &[CString]| v.iter().map(|x| x.as_ptr()).chain([std::ptr::null()]).collect::<Vec<_>>();
        let (a, e) = (point(&args), point(&vars));
        let mut size = libc::winsize { ws_row: 12, ws_col: 4000, ws_xpixel: 0, ws_ypixel: 0 };
        let mut fd = -1;
        let pid = unsafe { libc::forkpty(&mut fd, std::ptr::null_mut(), std::ptr::null_mut(), &mut size) };
        if pid < 0 { return Err(std::io::Error::last_os_error().to_string()); }
        if pid == 0 {
            unsafe {
                let mut none: libc::sigset_t = std::mem::zeroed();
                libc::sigemptyset(&mut none); libc::sigprocmask(libc::SIG_SETMASK, &none, std::ptr::null_mut());
                for f in 3..1024 { libc::close(f); }
                libc::chdir(dir.as_ptr()); libc::execve(a[0], a.as_ptr(), e.as_ptr()); libc::_exit(127)
            }
        }
        let r = env.new_long_array(2).map_err(s)?;
        env.set_long_array_region(&r, 0, &[pid as jlong, fd as jlong]).map_err(s)?;
        Ok(r.into_raw())
    })
}

/// Ends it and clears it away.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_red9_hand_Native_end(_: JNIEnv, _: JClass, pid: jint) -> jboolean {
    unsafe { libc::kill(-pid, libc::SIGKILL); libc::kill(pid, libc::SIGKILL); (libc::waitpid(pid, std::ptr::null_mut(), 0) == pid) as jboolean }
}
