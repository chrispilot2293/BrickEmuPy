/*
 * Android JNI bridge for maragotchi/tamaemu (S1C33 Color Tamagotchi emulator, GPL-3.0).
 * Integrates Plus Color, Plus Color Hexagontchi, iD, iD Melody, iD L, P's, 4U, and 4U+
 * natively into BrickEmuPy-Android with 128x128 ARGB_8888 rendering, hardware BCD RTC sync,
 * 40-byte AudioEngine event streaming, NOR flash .sav persistence, and exact state snapshots.
 */

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <android/log.h>
#include "emu.h"

#define LOG_TAG "TamaEmuJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)

#define TAMA_BUILD_ID "brickemupy-android-2.0"
#define AUDIO_REC_BYTES 40

typedef struct {
    Emu emu;
    unsigned tone_ev_r;
    double audio_base_sec;
    uint64_t audio_base_cyc;
    int audio_inited;
    char sav_path[1024];
} TamaJniSession;

static inline uint8_t to_bcd(int v) {
    if (v < 0) v = 0;
    if (v > 99) v = 99;
    return (uint8_t)(((v / 10) << 4) | (v % 10));
}

static inline void pack_le32(uint8_t *dst, int32_t v) {
    uint32_t u = (uint32_t)v;
    dst[0] = (uint8_t)(u & 0xFFu);
    dst[1] = (uint8_t)((u >> 8) & 0xFFu);
    dst[2] = (uint8_t)((u >> 16) & 0xFFu);
    dst[3] = (uint8_t)((u >> 24) & 0xFFu);
}

static inline void pack_le64_double(uint8_t *dst, double d) {
    uint64_t u = 0;
    memcpy(&u, &d, sizeof(double));
    for (int i = 0; i < 8; i++) {
        dst[i] = (uint8_t)((u >> (i * 8)) & 0xFFu);
    }
}

static void write_s1c33_rtc(Emu *e, int year, int month, int day, int dow, int hour24, int minute, int second) {
    uint32_t base = e->dev.io_base;
    if (0x301928u < base || (0x301928u - base) >= sizeof(e->ioram)) return;
    e->ioram[0x301910u - base] = to_bcd(second % 60);
    e->ioram[0x301914u - base] = to_bcd(minute % 60);
    e->ioram[0x301918u - base] = to_bcd(hour24 % 24);
    e->ioram[0x30191Cu - base] = to_bcd(day < 1 ? 1 : (day > 31 ? 31 : day));
    e->ioram[0x301920u - base] = to_bcd(month < 1 ? 1 : (month > 12 ? 12 : month));
    e->ioram[0x301924u - base] = to_bcd(year % 100);
    e->ioram[0x301928u - base] = (uint8_t)(dow % 7);
}

static int flush_sav_internal(TamaJniSession *s, const char *override_path) {
    const char *path = (override_path && override_path[0]) ? override_path : s->sav_path;
    if (!path || !path[0] || !s->emu.rom || s->emu.dev.rom_size == 0) return 0;
    if (!s->emu.flash_dirty) return 1;
    FILE *f = fopen(path, "wb");
    if (!f) {
        LOGE("Cannot write flash save %s", path);
        return 0;
    }
    size_t written = fwrite(s->emu.rom, 1, s->emu.dev.rom_size, f);
    fclose(f);
    if (written == s->emu.dev.rom_size) {
        s->emu.flash_dirty = false;
        return 1;
    }
    return 0;
}

JNIEXPORT jlong JNICALL
Java_com_brickemupy_android_emulation_TamaColorNative_nativeCreate(
        JNIEnv *env, jclass clazz,
        jstring jDeviceKey, jstring jRomPath, jstring jSavPath) {
    (void)clazz;
    if (!jDeviceKey || !jRomPath) return 0;

    const char *dev_key = (*env)->GetStringUTFChars(env, jDeviceKey, NULL);
    const char *rom_path = (*env)->GetStringUTFChars(env, jRomPath, NULL);
    const char *sav_path = jSavPath ? (*env)->GetStringUTFChars(env, jSavPath, NULL) : NULL;

    const DeviceProfile *prof = device_find(dev_key);
    if (!prof) {
        LOGE("Unknown tamaemu device profile: %s", dev_key);
        (*env)->ReleaseStringUTFChars(env, jDeviceKey, dev_key);
        (*env)->ReleaseStringUTFChars(env, jRomPath, rom_path);
        if (sav_path) (*env)->ReleaseStringUTFChars(env, jSavPath, sav_path);
        return 0;
    }

    TamaJniSession *s = (TamaJniSession *)calloc(1, sizeof(TamaJniSession));
    if (!s) {
        (*env)->ReleaseStringUTFChars(env, jDeviceKey, dev_key);
        (*env)->ReleaseStringUTFChars(env, jRomPath, rom_path);
        if (sav_path) (*env)->ReleaseStringUTFChars(env, jSavPath, sav_path);
        return 0;
    }

    s->emu.dev = *prof;
    s->emu.cmu.osc3_hz = prof->osc3_hz;
    s->emu.rtc_mult = 1;
    s->emu.stay_awake = false;
    s->emu.rom = (uint8_t *)calloc(1, s->emu.dev.rom_size);
    if (!s->emu.rom) {
        free(s);
        (*env)->ReleaseStringUTFChars(env, jDeviceKey, dev_key);
        (*env)->ReleaseStringUTFChars(env, jRomPath, rom_path);
        if (sav_path) (*env)->ReleaseStringUTFChars(env, jSavPath, sav_path);
        return 0;
    }

    FILE *rf = fopen(rom_path, "rb");
    if (!rf) {
        LOGE("Cannot open ROM %s", rom_path);
        free(s->emu.rom);
        free(s);
        (*env)->ReleaseStringUTFChars(env, jDeviceKey, dev_key);
        (*env)->ReleaseStringUTFChars(env, jRomPath, rom_path);
        if (sav_path) (*env)->ReleaseStringUTFChars(env, jSavPath, sav_path);
        return 0;
    }
    size_t got = fread(s->emu.rom, 1, s->emu.dev.rom_size, rf);
    fclose(rf);
    if (got < 65536) {
        LOGE("ROM file too small (%zu bytes): %s", got, rom_path);
        free(s->emu.rom);
        free(s);
        (*env)->ReleaseStringUTFChars(env, jDeviceKey, dev_key);
        (*env)->ReleaseStringUTFChars(env, jRomPath, rom_path);
        if (sav_path) (*env)->ReleaseStringUTFChars(env, jSavPath, sav_path);
        return 0;
    }

    if (sav_path && sav_path[0]) {
        snprintf(s->sav_path, sizeof(s->sav_path), "%s", sav_path);
        FILE *sf = fopen(sav_path, "rb");
        if (sf) {
            size_t sgot = fread(s->emu.rom, 1, s->emu.dev.rom_size, sf);
            fclose(sf);
            LOGI("Loaded flash save (%zu bytes) for %s", sgot, dev_key);
        }
    }

    cpu_reset(&s->emu);
    s->tone_ev_r = s->emu.tone_ev_w;
    s->audio_inited = 0;

    LOGI("Initialized tamaemu profile=%s rom=%zu pc=0x%08x", dev_key, got, s->emu.pc);

    (*env)->ReleaseStringUTFChars(env, jDeviceKey, dev_key);
    (*env)->ReleaseStringUTFChars(env, jRomPath, rom_path);
    if (sav_path) (*env)->ReleaseStringUTFChars(env, jSavPath, sav_path);

    return (jlong)(intptr_t)s;
}

JNIEXPORT jint JNICALL
Java_com_brickemupy_android_emulation_TamaColorNative_nativeStepFrame(
        JNIEnv *env, jclass clazz,
        jlong handle,
        jint btnMask,
        jint rtcMult,
        jboolean stayAwake,
        jdouble wallRelSec,
        jintArray jOutPixels,
        jbyteArray jOutAudio) {
    (void)clazz;
    if (!handle) return -1;
    TamaJniSession *s = (TamaJniSession *)(intptr_t)handle;
    Emu *e = &s->emu;

    if (rtcMult < 1) rtcMult = 1;
    if (rtcMult > 100) rtcMult = 100;
    e->rtc_mult = rtcMult;
    e->stay_awake = (stayAwake == JNI_TRUE);

    double mclk = (e->cmu.mclk_hz > 0.0) ? e->cmu.mclk_hz : (e->dev.osc3_hz > 0.0 ? e->dev.osc3_hz : 20000000.0);
    uint64_t frame_cycles = (uint64_t)(mclk / 60.0);
    if (frame_cycles < 16000) frame_cycles = 16000;
    if (frame_cycles > 2000000) frame_cycles = 2000000;

    uint64_t start_cyc = e->cycles;
    uint64_t target_cyc = start_cyc + frame_cycles;
    uint8_t mask = (uint8_t)(btnMask & 0x07);

    periph_buttons(e, mask);

    while (e->cycles < target_cyc && !e->stopped) {
        cpu_step(e);
        if ((e->stay_awake || (e->rtc_mult > 1 && e->dev.wake_press_lost)) && e->dev.has_sleep_flag) {
            e->a0ram[e->dev.sleep_flag - e->dev.a0ram_base] = 0;
        }
        if (e->cycles - e->last_tick >= 256) {
            periph_tick(e, (uint32_t)(e->cycles - e->last_tick));
            e->last_tick = e->cycles;
            periph_buttons(e, mask);
        }
    }
    if (e->cycles > e->last_tick) {
        periph_tick(e, (uint32_t)(e->cycles - e->last_tick));
        e->last_tick = e->cycles;
    }

    /* Render 128x128 ARGB_8888 pixels directly into Java int[] */
    if (jOutPixels) {
        jsize px_len = (*env)->GetArrayLength(env, jOutPixels);
        if (px_len >= PANEL_W * PANEL_H) {
            jint *px = (*env)->GetIntArrayElements(env, jOutPixels, NULL);
            if (px) {
                int w = PANEL_W, h = PANEL_H;
                lcd_render(e, (uint32_t *)px, &w, &h);
                (*env)->ReleaseIntArrayElements(env, jOutPixels, px, 0);
            }
        }
    }

    /* Drain cycle-stamped T0 piezo ToneEv ring into 40-byte BrickEmuPy AudioEngine events */
    int audio_bytes = 0;
    if (jOutAudio && s->tone_ev_r != e->tone_ev_w) {
        jsize cap = (*env)->GetArrayLength(env, jOutAudio);
        if (e->tone_ev_w - s->tone_ev_r > TONE_EV_N) {
            s->tone_ev_r = e->tone_ev_w - TONE_EV_N;
        }
        if (!s->audio_inited) {
            s->audio_inited = 1;
            s->audio_base_cyc = start_cyc;
            s->audio_base_sec = wallRelSec;
        }

        jbyte *abuf = (*env)->GetByteArrayElements(env, jOutAudio, NULL);
        if (abuf) {
            uint8_t *dst = (uint8_t *)abuf;
            while (s->tone_ev_r != e->tone_ev_w && (audio_bytes + AUDIO_REC_BYTES) <= cap) {
                struct ToneEv *ev = &e->tone_ev[s->tone_ev_r % TONE_EV_N];
                s->tone_ev_r++;

                double dt = (ev->cyc >= start_cyc)
                        ? ((double)(ev->cyc - start_cyc) / mclk)
                        : 0.0;
                if (dt > 0.05) dt = 0.05;
                double goal_sec = wallRelSec + dt;
                int32_t flags = ev->on ? 0 : 1;
                double freq = (double)ev->freq;
                double amp = ev->on ? 0.85 : 0.0;

                pack_le32(dst + audio_bytes + 0, 0);          /* channel 0 */
                pack_le32(dst + audio_bytes + 4, flags);      /* 0=tone, 1=stop */
                pack_le64_double(dst + audio_bytes + 8, freq);
                pack_le64_double(dst + audio_bytes + 16, amp);
                pack_le64_double(dst + audio_bytes + 24, goal_sec);
                pack_le64_double(dst + audio_bytes + 32, 0.0);
                audio_bytes += AUDIO_REC_BYTES;
            }
            (*env)->ReleaseByteArrayElements(env, jOutAudio, abuf, 0);
        }
    }

    return (jint)audio_bytes;
}

JNIEXPORT void JNICALL
Java_com_brickemupy_android_emulation_TamaColorNative_nativeSyncClock(
        JNIEnv *env, jclass clazz,
        jlong handle,
        jint year, jint month, jint day, jint dow,
        jint hour24, jint minute, jint second) {
    (void)env; (void)clazz;
    if (!handle) return;
    TamaJniSession *s = (TamaJniSession *)(intptr_t)handle;
    write_s1c33_rtc(&s->emu, year, month, day, dow, hour24, minute, second);
}

JNIEXPORT void JNICALL
Java_com_brickemupy_android_emulation_TamaColorNative_nativeReset(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    if (!handle) return;
    TamaJniSession *s = (TamaJniSession *)(intptr_t)handle;
    cpu_reset(&s->emu);
    s->tone_ev_r = s->emu.tone_ev_w;
    s->audio_inited = 0;
}

JNIEXPORT void JNICALL
Java_com_brickemupy_android_emulation_TamaColorNative_nativeNfcTouch(
        JNIEnv *env, jclass clazz, jlong handle, jboolean on) {
    (void)env; (void)clazz;
    if (!handle) return;
    TamaJniSession *s = (TamaJniSession *)(intptr_t)handle;
    if (s->emu.dev.nfc_pn512) {
        pn512_probe_set(&s->emu, on == JNI_TRUE ? 1 : 0);
    }
}

JNIEXPORT jbyteArray JNICALL
Java_com_brickemupy_android_emulation_TamaColorNative_nativeExportState(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    if (!handle) return NULL;
    TamaJniSession *s = (TamaJniSession *)(intptr_t)handle;
    uint8_t *blob = NULL;
    size_t blob_len = 0;
    char why[128] = {0};
    if (!state_encode(&s->emu, TAMA_BUILD_ID, &blob, &blob_len, why, sizeof(why)) || !blob || blob_len == 0) {
        if (blob) free(blob);
        return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, (jsize)blob_len);
    if (out) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)blob_len, (const jbyte *)blob);
    }
    free(blob);
    return out;
}

JNIEXPORT jboolean JNICALL
Java_com_brickemupy_android_emulation_TamaColorNative_nativeImportState(
        JNIEnv *env, jclass clazz, jlong handle, jbyteArray jStateBytes) {
    (void)clazz;
    if (!handle || !jStateBytes) return JNI_FALSE;
    TamaJniSession *s = (TamaJniSession *)(intptr_t)handle;
    jsize len = (*env)->GetArrayLength(env, jStateBytes);
    if (len <= 0) return JNI_FALSE;
    jbyte *bytes = (*env)->GetByteArrayElements(env, jStateBytes, NULL);
    if (!bytes) return JNI_FALSE;
    char why[128] = {0};
    StateResult res = state_decode(&s->emu, (const uint8_t *)bytes, (size_t)len, TAMA_BUILD_ID, why, sizeof(why));
    (*env)->ReleaseByteArrayElements(env, jStateBytes, bytes, JNI_ABORT);
    if (res == STATE_LOADED) {
        s->tone_ev_r = s->emu.tone_ev_w;
        s->audio_inited = 0;
        return JNI_TRUE;
    }
    LOGI("State restore skipped (%d): %s", (int)res, why);
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_brickemupy_android_emulation_TamaColorNative_nativeFlushSave(
        JNIEnv *env, jclass clazz, jlong handle, jstring jSavPath) {
    (void)clazz;
    if (!handle) return JNI_FALSE;
    TamaJniSession *s = (TamaJniSession *)(intptr_t)handle;
    const char *path = jSavPath ? (*env)->GetStringUTFChars(env, jSavPath, NULL) : NULL;
    int ok = flush_sav_internal(s, path);
    if (path) (*env)->ReleaseStringUTFChars(env, jSavPath, path);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_brickemupy_android_emulation_TamaColorNative_nativeDestroy(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    if (!handle) return;
    TamaJniSession *s = (TamaJniSession *)(intptr_t)handle;
    flush_sav_internal(s, NULL);
    if (s->emu.rom) {
        free(s->emu.rom);
        s->emu.rom = NULL;
    }
    free(s);
}
