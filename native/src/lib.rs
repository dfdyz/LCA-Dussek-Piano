use dussek::{
    felt::FeltEdit, instrument::FeltLeveling, spec, velocity::VelocityCurve, Engine, Event,
    Instrument, Params,
};
use jni::{
    objects::{JByteBuffer, JClass, JString},
    sys::{jboolean, jint, jlong},
    JNIEnv,
};
use std::collections::BTreeMap;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Arc, Mutex};

const PARAMS: &str = "room=1.6722739,release=0.31622776,pedal=0.1,pedal_ring=0.31622776,hardness=1.8523233,voicing=0.05,volume=1.4046087,motor=1";
const TUNING: &str = "sustain=1.141208724975586,bass=0.8441028594970703,seed=1,mic=3,spacing=0.18781574249267577,distance=0.35513073205947876,pillow=0.14901132583618165,spread=1";

fn grand(dir: &str, lid_open: bool) -> Result<Box<Engine>, Box<dyn std::error::Error>> {
    let mut inst = Instrument::load(dir)?;
    let mut tuning = spec::tuning(inst.tuning, TUNING)?;
    if !lid_open {
        tuning.lid = 0.0;
    }
    let mut params = spec::params(Params::default(), PARAMS)?;

    // Match dussek render: re-level the piano with the edited felt, then avoid
    // applying the same hardness again at note-on.
    let mut felt = FeltEdit::default();
    felt.hardness_db = 20.0 * (params.hardness as f64).log10();
    params.hardness = 1.0;
    // The fixed felt preset needs a separate measured table for each piano.
    // Cache no voices or engines. A failed measurement leaves the entry vacant.
    type Table = Arc<Mutex<Option<FeltLeveling>>>;
    static LEVELS: Mutex<BTreeMap<String, Table>> = Mutex::new(BTreeMap::new());
    let table = LEVELS
        .lock()
        .unwrap_or_else(|err| err.into_inner())
        .entry(dir.to_owned())
        .or_default()
        .clone();
    // Measuring a new piano must not block an already-warm one.
    {
        let mut levels = table.lock().unwrap_or_else(|err| err.into_inner());
        let measured = match levels.as_ref() {
            Some(value) => value,
            None => levels.insert(inst.felt_leveling(&felt, &inst.level_rows()?)?),
        };
        inst = inst.with_felt_leveling(&felt, measured);
    }
    let mut engine = Box::new(Engine::with_tuning(inst, 48000.0, tuning)?);
    engine.set_params(params);
    Ok(engine)
}

#[no_mangle]
pub extern "system" fn Java_com_dfdyz_dpiano_audio_DussekSynth_create(
    mut env: JNIEnv,
    _: JClass,
    path: JString,
    lid_open: jboolean,
) -> jlong {
    let Ok(path) = env.get_string(&path) else {
        return 0;
    };
    let dir = String::from(path);
    let reason = match catch_unwind(|| grand(&dir, lid_open != 0)) {
        Ok(Ok(engine)) => return Box::into_raw(engine) as jlong,
        Ok(Err(error)) => error.to_string(),
        Err(_) => format!("Dussek initialization panicked for {dir}"),
    };
    let _ = env.throw_new("java/io/IOException", reason);
    0
}

// Both handles belong exclusively to the synthesis worker during handover.
#[no_mangle]
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_audio_DussekSynth_adopt(
    _: JNIEnv,
    _: JClass,
    next: jlong,
    old: jlong,
) -> jboolean {
    if next == 0 || old == 0 || next == old {
        return 0;
    }
    catch_unwind(AssertUnwindSafe(|| {
        (&mut *(next as *mut Engine)).adopt(&mut *(old as *mut Engine))
    }))
    .unwrap_or(false) as jboolean
}

// Only DussekSynth owns the handle and its two disjoint direct buffers.
#[no_mangle]
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_audio_DussekSynth_process(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    events: JByteBuffer,
    count: jint,
    pcm: JByteBuffer,
    frames: jint,
) {
    if handle == 0
        || !(1..=256).contains(&frames)
        || !(0..=256).contains(&count)
        || env.get_direct_buffer_capacity(&events).unwrap_or(0) < count as usize * 8
        || env.get_direct_buffer_capacity(&pcm).unwrap_or(0) < frames as usize * 8
    {
        let _ = env.throw_new(
            "java/lang/IllegalArgumentException",
            "Invalid Dussek render block",
        );
        return;
    }
    let (Ok(input), Ok(out)) = (
        env.get_direct_buffer_address(&events),
        env.get_direct_buffer_address(&pcm),
    ) else {
        return;
    };
    let engine = &mut *(handle as *mut Engine);
    let events = std::slice::from_raw_parts(input, count as usize * 8);
    let frames = frames as usize;
    let mut left = [0f32; 256];
    let mut right = [0f32; 256];
    if catch_unwind(AssertUnwindSafe(|| {
        render(engine, events, &mut left[..frames], &mut right[..frames]);
    }))
    .is_err()
    {
        let _ = env.throw_new("java/lang/IllegalStateException", "Dussek rendering failed");
        return;
    }
    for i in 0..frames {
        out.cast::<f32>().add(i * 2).write_unaligned(left[i]);
        out.cast::<f32>().add(i * 2 + 1).write_unaligned(right[i]);
    }
}

fn render(engine: &mut Engine, events: &[u8], left: &mut [f32], right: &mut [f32]) {
    let origin = engine.now();
    let mut start = 0;
    for event in events.chunks_exact(8) {
        let frame = u32::from_ne_bytes([event[0], event[1], event[2], event[3]]) as usize;
        let (status, key, value) = (event[4] & 0xf0, event[5], event[6]);
        if frame < start || frame >= left.len() || key > 127 || value > 127 {
            continue;
        }
        let at = origin + frame as u64;
        let action = match (status, key) {
            (0x90, 21..=108) if value > 0 => {
                engine.note_seen(value);
                let speed = engine.hammer_speed(key, VelocityCurve::STRAIGHT.apply(value));
                Event::NoteOn { key, speed }
            }
            (0x80 | 0x90, 21..=108) => {
                if value > 0 {
                    engine.queue(
                        at,
                        Event::ReleaseVelocity {
                            key,
                            velocity: value,
                        },
                    );
                }
                Event::KeyUp { key }
            }
            (0xb0, 64) => Event::Pedal {
                depth: value as f32 / 127.0,
            },
            (0xb0, 66) if value >= 64 => Event::SostenutoDown,
            (0xb0, 66) => Event::SostenutoUp,
            (0xb0, 67) => Event::SoftPedal {
                depth: value as f32 / 127.0,
            },
            (0xb0, 120 | 123) => {
                // Immediate controls clear queued events. Finish preceding audio first.
                if frame > start {
                    engine.process(&mut left[start..frame], &mut right[start..frame]);
                }
                start = frame;
                if key == 120 {
                    engine.silence();
                } else {
                    engine.all_keys_up();
                }
                continue;
            }
            _ => continue,
        };
        engine.queue(at, action);
    }
    engine.process(&mut left[start..], &mut right[start..]);
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_audio_DussekSynth_destroy(
    _: JNIEnv,
    _: JClass,
    handle: jlong,
) {
    if handle != 0 {
        drop(Box::from_raw(handle as *mut Engine));
    }
}
