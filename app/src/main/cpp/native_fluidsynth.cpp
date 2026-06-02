#include <jni.h>
#include <fluidsynth.h>
#include <android/log.h>
#include <cstdint>

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "NativeFluidSynth", __VA_ARGS__)

struct NativeSynth {
    fluid_settings_t* settings = nullptr;
    fluid_synth_t* synth = nullptr;
};

static NativeSynth* fromHandle(jlong handle) {
    return reinterpret_cast<NativeSynth*>(handle);
}

static fluid_player_t* playerFromHandle(jlong handle) {
    return reinterpret_cast<fluid_player_t*>(handle);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_midi_NativeFluidSynth_nativeCreate(JNIEnv*, jobject, jint sampleRate) {
    auto* ns = new NativeSynth();
    ns->settings = new_fluid_settings();
    if (!ns->settings) {
        delete ns;
        return 0;
    }
    fluid_settings_setnum(ns->settings, "synth.sample-rate", static_cast<double>(sampleRate));
    fluid_settings_setnum(ns->settings, "synth.gain", 0.4);
    ns->synth = new_fluid_synth(ns->settings);
    if (!ns->synth) {
        delete_fluid_settings(ns->settings);
        delete ns;
        return 0;
    }
    return reinterpret_cast<jlong>(ns);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_midi_NativeFluidSynth_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    auto* ns = fromHandle(handle);
    if (!ns) return;
    if (ns->synth) delete_fluid_synth(ns->synth);
    if (ns->settings) delete_fluid_settings(ns->settings);
    delete ns;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_midi_NativeFluidSynth_nativeLoadSoundFont(JNIEnv* env, jobject, jlong handle, jstring path) {
    auto* ns = fromHandle(handle);
    if (!ns || !ns->synth || !path) return -1;
    const char* cpath = env->GetStringUTFChars(path, nullptr);
    int id = fluid_synth_sfload(ns->synth, cpath, 1);
    env->ReleaseStringUTFChars(path, cpath);
    return id;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_midi_NativeFluidSynth_nativeSetGain(JNIEnv*, jobject, jlong handle, jfloat gain) {
    auto* ns = fromHandle(handle);
    if (!ns || !ns->synth) return;
    fluid_synth_set_gain(ns->synth, gain);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_midi_NativeFluidSynth_nativeProgramChange(JNIEnv*, jobject, jlong handle, jint channel, jint program) {
    auto* ns = fromHandle(handle);
    if (!ns || !ns->synth) return;
    fluid_synth_program_change(ns->synth, channel, program);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_midi_NativeFluidSynth_nativeControlChange(JNIEnv*, jobject, jlong handle, jint channel, jint control, jint value) {
    auto* ns = fromHandle(handle);
    if (!ns || !ns->synth) return;
    fluid_synth_cc(ns->synth, channel, control, value);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_midi_NativeFluidSynth_nativePitchBend(JNIEnv*, jobject, jlong handle, jint channel, jint value) {
    auto* ns = fromHandle(handle);
    if (!ns || !ns->synth) return;
    fluid_synth_pitch_bend(ns->synth, channel, value);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_midi_NativeFluidSynth_nativeNoteOn(JNIEnv*, jobject, jlong handle, jint channel, jint key, jint velocity) {
    auto* ns = fromHandle(handle);
    if (!ns || !ns->synth) return;
    fluid_synth_noteon(ns->synth, channel, key, velocity);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_midi_NativeFluidSynth_nativeNoteOff(JNIEnv*, jobject, jlong handle, jint channel, jint key) {
    auto* ns = fromHandle(handle);
    if (!ns || !ns->synth) return;
    fluid_synth_noteoff(ns->synth, channel, key);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_midi_NativeFluidSynth_nativeAllSoundsOff(JNIEnv*, jobject, jlong handle) {
    auto* ns = fromHandle(handle);
    if (!ns || !ns->synth) return;
    for (int ch = 0; ch < 16; ch++) {
        fluid_synth_all_sounds_off(ns->synth, ch);
        fluid_synth_all_notes_off(ns->synth, ch);
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_midi_NativeFluidSynth_nativeRender(JNIEnv* env, jobject, jlong handle, jshortArray buffer, jint frames) {
    auto* ns = fromHandle(handle);
    if (!ns || !ns->synth || !buffer || frames <= 0) return -1;
    jshort* out = env->GetShortArrayElements(buffer, nullptr);
    if (!out) return -2;
    int result = fluid_synth_write_s16(ns->synth, frames, out, 0, 2, out, 1, 2);
    env->ReleaseShortArrayElements(buffer, out, 0);
    return result;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_midi_NativeFluidSynth_nativePlayerCreate(JNIEnv*, jobject, jlong handle) {
    auto* ns = fromHandle(handle);
    if (!ns || !ns->synth) return 0;
    return reinterpret_cast<jlong>(new_fluid_player(ns->synth));
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_midi_NativeFluidSynth_nativePlayerDestroy(JNIEnv*, jobject, jlong playerHandle) {
    auto* player = playerFromHandle(playerHandle);
    if (!player) return;
    delete_fluid_player(player);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_midi_NativeFluidSynth_nativePlayerAddMem(JNIEnv* env, jobject, jlong playerHandle, jbyteArray midiData) {
    auto* player = playerFromHandle(playerHandle);
    if (!player || !midiData) return -1;
    jsize len = env->GetArrayLength(midiData);
    jbyte* bytes = env->GetByteArrayElements(midiData, nullptr);
    if (!bytes) return -2;
    int result = fluid_player_add_mem(player, bytes, static_cast<size_t>(len));
    env->ReleaseByteArrayElements(midiData, bytes, JNI_ABORT);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_midi_NativeFluidSynth_nativePlayerPlay(JNIEnv*, jobject, jlong playerHandle) {
    auto* player = playerFromHandle(playerHandle);
    if (!player) return -1;
    return fluid_player_play(player);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_midi_NativeFluidSynth_nativePlayerStop(JNIEnv*, jobject, jlong playerHandle) {
    auto* player = playerFromHandle(playerHandle);
    if (!player) return -1;
    return fluid_player_stop(player);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_midi_NativeFluidSynth_nativePlayerSeek(JNIEnv*, jobject, jlong playerHandle, jint tick) {
    auto* player = playerFromHandle(playerHandle);
    if (!player) return -1;
    return fluid_player_seek(player, tick);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_midi_NativeFluidSynth_nativePlayerSetTempo(JNIEnv*, jobject, jlong playerHandle, jdouble tempoFactor) {
    auto* player = playerFromHandle(playerHandle);
    if (!player) return -1;
    return fluid_player_set_tempo(player, FLUID_PLAYER_TEMPO_INTERNAL, tempoFactor);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_midi_NativeFluidSynth_nativePlayerGetStatus(JNIEnv*, jobject, jlong playerHandle) {
    auto* player = playerFromHandle(playerHandle);
    if (!player) return -1;
    return fluid_player_get_status(player);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_midi_NativeFluidSynth_nativePlayerGetCurrentTick(JNIEnv*, jobject, jlong playerHandle) {
    auto* player = playerFromHandle(playerHandle);
    if (!player) return 0;
    return fluid_player_get_current_tick(player);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_midi_NativeFluidSynth_nativePlayerGetTotalTicks(JNIEnv*, jobject, jlong playerHandle) {
    auto* player = playerFromHandle(playerHandle);
    if (!player) return 0;
    return fluid_player_get_total_ticks(player);
}
