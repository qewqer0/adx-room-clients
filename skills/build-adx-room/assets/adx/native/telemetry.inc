#include <math.h>
#include <time.h>

enum TelemetryValue {
    RUN_GENERATION, RUN_FINISHED, RUN_VALID, RUN_PAUSED, ELAPSED, ACHIEVEMENT,
    DX_SCORE, MAX_DX_SCORE, COMBO, MAX_COMBO, CRITICAL, PERFECT, GREAT, GOOD,
    MISS, FAST, LATE, OFFSET_AVERAGE, NOTE_COUNT, TELEMETRY_VALUE_COUNT
};

struct TelemetryApi {
    Class *(*class_get_parent)(Class *);
};

static void telemetry_stage(const char *stage) {
    static const char *last;
    static time_t last_log;
    struct timespec timestamp;
    if (last == stage || clock_gettime(CLOCK_MONOTONIC, &timestamp) != 0
            || timestamp.tv_sec == last_log) return;
    last = stage;
    last_log = timestamp.tv_sec;
    __android_log_write(ANDROID_LOG_DEBUG, "AdxTelemetry", stage);
}

static Object *read_reference(struct Il2Cpp *api, Object *owner, const char *name) {
    if (!owner) return NULL;
    const Field *field = api->class_get_field_from_name(api->object_get_class(owner), name);
    if (!field) return NULL;
    Object *reference = NULL;
    api->field_get_value(owner, field, &reference);
    return reference;
}

static Object *read_static_reference(struct Il2Cpp *api, Class *klass, const char *name) {
    const Field *field = klass ? api->class_get_field_from_name(klass, name) : NULL;
    if (!field) return NULL;
    Object *reference = NULL;
    api->field_static_get_value(field, &reference);
    return reference;
}

static const Field *find_instance_field(struct Il2Cpp *api, struct TelemetryApi *extra,
                                        Class *klass, const char *name) {
    for (Class *level = klass; level; level = extra->class_get_parent(level)) {
        const Field *field = api->class_get_field_from_name(level, name);
        if (field) return field;
    }
    return NULL;
}

static Object *game_system(struct Il2Cpp *api, struct TelemetryApi *extra,
                           const Image *image, const char *name, const char **failure) {
    Class *klass = api->class_from_name(image, "AstroDX.Gameplay.Systems", name);
    if (!klass) {
        *failure = "Native system class unavailable";
        return NULL;
    }
    Object *instance = read_static_reference(api, extra->class_get_parent(klass),
                                             "<Instance>k__BackingField");
    if (!instance || api->object_get_class(instance) != klass) {
        *failure = "Native system singleton unavailable";
        return NULL;
    }
    const Field *field = find_instance_field(api, extra, klass, "m_CachedPtr");
    if (!field || !type_is(api, api->field_get_type(field), "System.IntPtr")) {
        *failure = "Unity object liveness field unavailable";
        return NULL;
    }
    uintptr_t native = 0;
    api->field_get_value(instance, field, &native);
    if (!native) *failure = "Unity scene object already destroyed";
    return native ? instance : NULL;
}

static bool telemetry_field(struct Il2Cpp *api, Object *item, const char *name, double *value) {
    if (!item) return false;
    const Field *field = api->class_get_field_from_name(api->object_get_class(item), name);
    if (!field) return false;
    switch (api->type_get_type(api->field_get_type(field))) {
        case 0x02: {
            bool bit = false;
            api->field_get_value(item, field, &bit);
            *value = bit;
            return true;
        }
        case 0x08: {
            int32_t number = 0;
            api->field_get_value(item, field, &number);
            *value = number;
            return true;
        }
        case 0x09: {
            uint32_t number = 0;
            api->field_get_value(item, field, &number);
            *value = number;
            return true;
        }
        case 0x0a: {
            int64_t number = 0;
            api->field_get_value(item, field, &number);
            *value = (double)number;
            return true;
        }
        case 0x0d:
            api->field_get_value(item, field, value);
            return isfinite(*value);
        default:
            return false;
    }
}

static double telemetry_calculated(struct Il2Cpp *api, struct StartApi *calls,
                                   Object *item, const char *name, int argc,
                                   void **args, const char *return_name) {
    if (!item) return NAN;
    Class *klass = api->object_get_class(item);
    const Method *method = calls->class_get_method_from_name(klass, name, argc);
    if (!method || (argc == 1 && !type_is(api, calls->method_get_param(method, 0), "System.Boolean")))
        return NAN;
    Object *error = NULL;
    Object *boxed = calls->runtime_invoke(method, item, args, &error);
    if (!boxed || error || !type_is(api, calls->class_get_type(api->object_get_class(boxed)), return_name))
        return NAN;
    const void *value = api->object_unbox(boxed);
    if (!value) return NAN;
    if (!strcmp(return_name, "System.Int32")) return *(const int32_t *)value;
    return *(const double *)value;
}

static bool read_telemetry(struct Il2Cpp *api, struct StartApi *calls,
                           struct TelemetryApi *extra, Domain *domain, double *values) {
    // Called serially by OriginalTelemetry. No managed addresses are returned to Java.
    static Object *last_system;
    static Object *last_sequence;
    static Object *last_statistics;
    static uint32_t generation;
    const Image *image = find_image(api, domain, "AstroDX.Runtime.dll");
    if (!image) {
        telemetry_stage("Original runtime assembly unavailable");
        return false;
    }
    const char *system_failure = NULL;
    Object *system = game_system(api, extra, image, "GameSystem", &system_failure);
    Class *persistent = api->class_from_name(image, "AstroDX.Globals", "Persistent");
    Object *sequence = read_static_reference(api, persistent, "<GameSequence>k__BackingField");
    const char *scoring_failure = NULL;
    Object *score_system = game_system(api, extra, image, "StatisticsSystem", &scoring_failure);
    Object *stats = read_reference(api, score_system, "<Statistics>k__BackingField");
    bool result = false;
    if (!system || !stats) {
        // Finish transfers the live Statistics object to the sequence before changing scenes.
        // A quit without completing the song does not make that transfer.
        stats = read_reference(api, sequence, "statistics");
        if (!stats || stats != last_statistics || sequence != last_sequence) {
            telemetry_stage(system_failure ? system_failure : scoring_failure ? scoring_failure
                    : "Game system active; waiting for live counters");
            return false;
        }
        result = true;
    }

    Object *scoring = read_reference(api, stats, "<AchievementStats>k__BackingField");
    Object *combo = read_reference(api, stats, "<ComboStats>k__BackingField");
    Object *judgements = read_reference(api, stats, "<JudgementStats>k__BackingField");
    Object *dx = read_reference(api, stats, "<DxScoreStats>k__BackingField");
    Object *offset = read_reference(api, stats, "<FluctuationStats>k__BackingField");
    if (!scoring || !combo || !judgements || !dx || !offset) {
        telemetry_stage("Original statistics missing expected counters");
        return false;
    }

    if (!result && (system != last_system || sequence != last_sequence || stats != last_statistics)) {
        last_system = system;
        last_sequence = sequence;
        last_statistics = stats;
        ++generation;
    }
    values[RUN_GENERATION] = generation;
    double practice = 0;
    if (result) {
        values[RUN_FINISHED] = 1;
    } else if (!telemetry_field(api, system, "<FinishCalled>k__BackingField", &values[RUN_FINISHED])
            || !telemetry_field(api, system, "<Paused>k__BackingField", &values[RUN_PAUSED])
            || !telemetry_field(api, system, "<InPracticeMode>k__BackingField", &practice)) {
        telemetry_stage("Original game state fields unavailable");
        return false;
    }
    if (!telemetry_field(api, stats, "<Valid>k__BackingField", &values[RUN_VALID])) {
        telemetry_stage("Original validity field unavailable");
        return false;
    }
    if (practice) values[RUN_VALID] = 0;

    const char *music_failure = NULL;
    Object *music = game_system(api, extra, image, "MusicSystem", &music_failure);
    values[ELAPSED] = NAN;
    telemetry_field(api, music, "<NonOffsetTime>k__BackingField", &values[ELAPSED]);
    bool precise = true;
    void *args[] = {&precise};
    values[ACHIEVEMENT] = telemetry_calculated(api, calls, scoring, "GetAchievement", 1, args, "System.Double");
    values[MAX_DX_SCORE] = telemetry_calculated(api, calls, dx, "get_TotalDxScore", 0, NULL, "System.Int32");
    values[NOTE_COUNT] = telemetry_calculated(api, calls, judgements, "get_MaxNoteCount", 0, NULL, "System.Int32");
    values[OFFSET_AVERAGE] = NAN;
    double notes_with_offset = 0;
    if (telemetry_field(api, offset, "<NotesCounted>k__BackingField", &notes_with_offset) && notes_with_offset > 0) {
        values[OFFSET_AVERAGE] = 1000.0 * telemetry_calculated(api, calls, offset,
                "get_Deviation", 0, NULL, "System.Double");
    }

    static const char *const grades[] = {"<JudgedCriticalCount>k__BackingField",
        "<JudgedPerfectCount>k__BackingField", "<JudgedGreatCount>k__BackingField",
        "<JudgedGoodCount>k__BackingField", "<JudgedMissCount>k__BackingField"};
    for (int i = 0; i < 5; i++) {
        if (!telemetry_field(api, judgements, grades[i], &values[CRITICAL + i])) {
            telemetry_stage("Original judgement counters unavailable");
            return false;
        }
    }
    bool available = isfinite(values[ACHIEVEMENT])
        && telemetry_field(api, dx, "<DxScore>k__BackingField", &values[DX_SCORE])
        && telemetry_field(api, combo, "<LastCombo>k__BackingField", &values[COMBO])
        && telemetry_field(api, combo, "<MaxCombo>k__BackingField", &values[MAX_COMBO])
        && telemetry_field(api, offset, "<EarlyCount>k__BackingField", &values[FAST])
        && telemetry_field(api, offset, "<LateCount>k__BackingField", &values[LATE]);
    if (!available) telemetry_stage("Original score counters unavailable");
    else if (!values[RUN_VALID]) telemetry_stage("Original play excluded from scoring");
    else if (values[RUN_FINISHED]) telemetry_stage("Original final score available");
    else telemetry_stage("Original live score available");
    return available;
}

JNIEXPORT jdoubleArray JNICALL Java_io_chartroom_adxpatch_OriginalTelemetry_readNative(
        JNIEnv *env, jclass type) {
    (void)type;
    void *module = dlopen("libil2cpp.so", RTLD_NOW | RTLD_NOLOAD);
    if (!module) return NULL;
    struct Il2Cpp api;
    struct StartApi calls;
    struct TelemetryApi extra = {
        .class_get_parent = (__typeof__(extra.class_get_parent)) dlsym(module, "il2cpp_class_get_parent")
    };
    jdoubleArray result = NULL;
    if (extra.class_get_parent && bind(module, &api) && bind_start(module, &calls)) {
        Domain *domain = api.domain_get();
        if (domain) {
            Thread *thread = api.thread_current();
            bool attach = thread == NULL;
            if (attach) thread = api.thread_attach(domain);
            if (thread) {
                double values[TELEMETRY_VALUE_COUNT] = {0};
                if (read_telemetry(&api, &calls, &extra, domain, values)) {
                    result = (*env)->NewDoubleArray(env, TELEMETRY_VALUE_COUNT);
                    if (result) (*env)->SetDoubleArrayRegion(env, result, 0, TELEMETRY_VALUE_COUNT, values);
                }
                if (attach) api.thread_detach(thread);
            }
        }
    }
    dlclose(module);
    return result;
}
