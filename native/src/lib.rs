use dussek::{
    felt::FeltEdit,
    instrument::{Dynamics, FeltLeveling},
    spec,
    velocity::VelocityCurve,
    Engine, Event, Instrument, Params, RadiationCache,
};
use jni::{
    objects::{JByteBuffer, JClass, JFloatArray, JString},
    sys::{jboolean, jdouble, jint, jlong},
    JNIEnv,
};
use std::collections::BTreeMap;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Mutex, OnceLock};

const PARAMS: &str = "release=0.31622776,pedal=0.1,pedal_ring=0.31622776,motor=1";
const TUNING: &str = "mic=3,spacing=0.18781574249267577,distance=0.35513073205947876,spread=1";

struct Piano {
    engine: Box<Engine>,
    curve: VelocityCurve,
    original: [f32; 352],
    provisional: bool,
}

type Level = (FeltEdit, FeltLeveling);
static LEVELS: Mutex<BTreeMap<String, Level>> = Mutex::new(BTreeMap::new());

struct Grand {
    dir: String,
    inst: Instrument,
    rows: OnceLock<Result<(Dynamics, Vec<f64>), String>>,
    levels: Mutex<Option<Level>>,
    radiation: Mutex<RadiationCache>,
}

#[no_mangle]
pub extern "system" fn Java_com_dfdyz_dpiano_client_audio_DussekSynth_loadGrand(
    mut env: JNIEnv,
    _: JClass,
    path: JString,
) -> jlong {
    let Ok(dir) = env.get_string(&path).map(String::from) else {
        return 0;
    };
    let result = catch_unwind(|| {
        let inst = Instrument::load(&dir)?;
        let levels = LEVELS.lock().unwrap().get(&dir).cloned();
        Ok::<_, Box<dyn std::error::Error>>(Box::new(Grand {
            dir,
            inst,
            rows: OnceLock::new(),
            levels: Mutex::new(levels),
            radiation: Mutex::default(),
        }))
    });
    let reason = match result {
        Ok(Ok(source)) => return Box::into_raw(source) as jlong,
        Ok(Err(error)) => error.to_string(),
        Err(_) => "Dussek instrument load panicked".to_owned(),
    };
    let _ = env.throw_new("java/io/IOException", reason);
    0
}

// The owner joins both builder threads before releasing this cache.
#[no_mangle]
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_client_audio_DussekSynth_freeGrand(
    _: JNIEnv,
    _: JClass,
    cache: jlong,
) {
    drop(Box::from_raw(cache as *mut Grand));
}

fn grand(
    source: &Grand,
    lid_open: bool,
    hardness: f64,
    regulation: &str,
    quick: bool,
    bends: &str,
) -> Result<Box<Piano>, Box<dyn std::error::Error>> {
    let inst = &source.inst;
    let mut tuning = spec::tuning(spec::tuning(inst.tuning, TUNING)?, regulation)?;
    if !lid_open {
        tuning.lid = 0.0;
    }
    let mut params = spec::params(Params::default(), PARAMS)?;

    // Match dussek render: re-level the piano with the edited felt, then avoid
    // applying the same hardness again at note-on.
    let mut original = [0f32; 352];
    for (i, key) in inst.felt().iter().enumerate() {
        original[88 + i] = key.p as f32;
        original[176 + i] = key.core05 as f32;
        original[264 + i] = key.core_depth_mm as f32;
    }
    let mut felt = FeltEdit::try_parse(bends).ok_or("Invalid felt curves")?;
    felt.hardness_db = hardness;
    params.hardness = 1.0;
    let mut provisional = false;
    let edited = if felt.is_shipped() {
        inst.clone()
    } else {
        let cached = source.levels.lock().unwrap().clone();
        let levels = match cached {
            Some((key, levels)) if key == felt => levels,
            previous if quick => {
                provisional = true;
                previous
                    .map(|(_, levels)| levels)
                    .unwrap_or_else(|| FeltLeveling {
                        dynamics: inst.dynamics.clone(),
                        shift: Vec::new(),
                    })
            }
            _ => {
                let rows = source
                    .rows
                    .get_or_init(|| inst.level_rows().map_err(|e| e.to_string()));
                let levels = inst.felt_leveling(&felt, rows.as_ref().map_err(String::as_str)?)?;
                *source.levels.lock().unwrap() = Some((felt, levels.clone()));
                LEVELS
                    .lock()
                    .unwrap()
                    .insert(source.dir.clone(), (felt, levels.clone()));
                levels
            }
        };
        inst.with_felt_leveling(&felt, &levels)
    };
    // Build on a snapshot so a measurement never blocks another preview.
    let mut radiation = source.radiation.lock().unwrap().clone();
    let mut engine = Box::new(Engine::with_cache(edited, 48000.0, tuning, &mut radiation)?);
    *source.radiation.lock().unwrap() = radiation;
    engine.set_params(params);
    Ok(Box::new(Piano {
        engine,
        curve: VelocityCurve::STRAIGHT,
        original,
        provisional,
    }))
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_client_audio_DussekSynth_create(
    mut env: JNIEnv,
    _: JClass,
    cache: jlong,
    lid_open: jboolean,
    hardness: jdouble,
    regulation: JString,
    quick: jboolean,
    bends: JString,
) -> jlong {
    let source = &*(cache as *const Grand);
    let Ok(regulation) = env.get_string(&regulation).map(String::from) else {
        return 0;
    };

    let Ok(text) = env.get_string(&bends) else {
        return 0;
    };
    let bends = String::from(text);
    let reason = match catch_unwind(|| {
        grand(
            source,
            lid_open != 0,
            hardness,
            &regulation,
            quick != 0,
            &bends,
        )
    }) {
        Ok(Ok(engine)) => return Box::into_raw(engine) as jlong,
        Ok(Err(error)) => error.to_string(),
        Err(_) => format!("Dussek initialization panicked for {}", source.dir),
    };
    let _ = env.throw_new("java/io/IOException", reason);
    0
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_client_audio_DussekSynth_provisional(
    _: JNIEnv,
    _: JClass,
    handle: jlong,
) -> jboolean {
    (*(handle as *const Piano)).provisional as jboolean
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_client_audio_DussekSynth_original(
    env: JNIEnv,
    _: JClass,
    handle: jlong,
    output: JFloatArray,
) {
    if let Some(piano) = (handle as *const Piano).as_ref() {
        let _ = env.set_float_array_region(&output, 0, &piano.original);
    }
}

// Both handles belong exclusively to the synthesis worker during handover.
#[no_mangle]
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_client_audio_DussekSynth_adopt(
    _: JNIEnv,
    _: JClass,
    next: jlong,
    old: jlong,
) -> jboolean {
    if next == 0 || old == 0 || next == old {
        return 0;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let target = &mut *(next as *mut Piano);
        let params = target.engine.params();
        let adopted = target.engine.adopt(&mut (*(old as *mut Piano)).engine);
        target.engine.set_params(params);
        adopted
    }))
    .unwrap_or(false) as jboolean
}

// Only DussekSynth owns the handle and its two disjoint direct buffers.
#[no_mangle]
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_client_audio_DussekSynth_process(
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
    let piano = &mut *(handle as *mut Piano);
    let events = std::slice::from_raw_parts(input, count as usize * 8);
    let frames = frames as usize;
    let mut left = [0f32; 256];
    let mut right = [0f32; 256];
    if catch_unwind(AssertUnwindSafe(|| {
        render(
            &mut piano.engine,
            &piano.curve,
            events,
            &mut left[..frames],
            &mut right[..frames],
        );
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

// Called between blocks on the engine owner thread, only when the UI requests a frame.
#[no_mangle]
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_client_audio_DussekSynth_snapshot(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    output: JFloatArray,
) {
    use dussek::telemetry::{KeyFrame, KEY_DAMPER, VIZ_PARTIALS};
    const STRIDE: usize = 4 + VIZ_PARTIALS;
    let Some(engine) = (handle as *const Piano).as_ref().map(|p| &p.engine) else {
        return;
    };
    let mut frame = [0.0f32; 88 * STRIDE];
    if catch_unwind(AssertUnwindSafe(|| {
        // KeyFrame is a repr(C) record containing only numbers and numeric arrays.
        let mut keys: [KeyFrame; 88] = std::mem::zeroed();
        engine.viz_keys(&mut keys);
        for (row, key) in frame.chunks_exact_mut(STRIDE).zip(&keys) {
            row[0] = key.length;
            row[1] = if key.flags & KEY_DAMPER == 0 {
                -1.0
            } else {
                key.engage
            };
            row[2] = if key.struck_at == 0 {
                -1.0
            } else {
                engine.now().saturating_sub(key.struck_at) as f32 / 48000.0
            };
            row[3] = key.speed;
            // Match VizPanel: add sympathetic ringing in power, magnified 2.5 times.
            for i in 0..VIZ_PARTIALS {
                row[4 + i] = key.amp[i].hypot(2.5 * key.ring[i]);
            }
        }
    }))
    .is_err()
        || env.set_float_array_region(&output, 0, &frame).is_err()
    {
        let _ = env.throw_new(
            "java/lang/IllegalStateException",
            "Cannot read Dussek strings",
        );
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_client_audio_DussekSynth_controls(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    volume: jdouble,
    room: jdouble,
    dynamics: jdouble,
    variation: jint,
    restrike: jboolean,
    points: JString,
    wear: JString,
) {
    let Some(piano) = (handle as *mut Piano).as_mut() else {
        return;
    };
    let Ok(text) = env.get_string(&points) else {
        return;
    };
    piano.curve = VelocityCurve::parse(&String::from(text));
    let Ok(wear) = env.get_string(&wear).map(String::from) else {
        return;
    };
    let Ok(mut params) = spec::params(piano.engine.params(), &wear) else {
        return;
    };
    let gain = |db: f64| {
        if db <= -40.0 {
            0.0
        } else {
            10f64.powf(db / 20.0) as f32
        }
    };
    params.volume = gain(volume);
    params.room = gain(room);
    params.dynamics = dynamics as f32;
    params.variation = variation as f32 / 100.0;
    params.restrike = restrike as f32;
    piano.engine.set_params(params);
}

#[no_mangle]
pub extern "system" fn Java_com_dfdyz_dpiano_client_audio_DussekSynth_plot(
    mut env: JNIEnv,
    _: JClass,
    points: JString,
    output: JFloatArray,
) {
    let Ok(text) = env.get_string(&points) else {
        return;
    };
    let curve = VelocityCurve::parse(&String::from(text));
    let Ok(count) = env.get_array_length(&output) else {
        return;
    };
    if count < 2 {
        return;
    }
    let values: Vec<f32> = (0..count)
        .map(|i| curve.at(1.0 + 126.0 * i as f64 / (count - 1) as f64) as f32)
        .collect();
    let _ = env.set_float_array_region(&output, 0, &values);
}

fn render(
    engine: &mut Engine,
    curve: &VelocityCurve,
    events: &[u8],
    left: &mut [f32],
    right: &mut [f32],
) {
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
                let speed = engine.hammer_speed(key, curve.apply(value));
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
pub unsafe extern "system" fn Java_com_dfdyz_dpiano_client_audio_DussekSynth_destroy(
    _: JNIEnv,
    _: JClass,
    handle: jlong,
) {
    if handle != 0 {
        drop(Box::from_raw(handle as *mut Piano));
    }
}
