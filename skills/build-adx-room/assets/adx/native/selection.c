#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>

typedef struct Domain Domain;
typedef struct Thread Thread;
typedef struct Assembly Assembly;
typedef struct Image Image;
typedef struct Class Class;
typedef struct Method Method;
typedef struct Type Type;
typedef struct Field Field;
typedef struct Object Object;
typedef struct String String;

struct Il2Cpp {
    Domain *(*domain_get)(void);
    Thread *(*thread_current)(void);
    Thread *(*thread_attach)(Domain *);
    void (*thread_detach)(Thread *);
    const Assembly **(*domain_get_assemblies)(const Domain *, size_t *);
    const Image *(*assembly_get_image)(const Assembly *);
    const char *(*image_get_name)(const Image *);
    Class *(*class_from_name)(const Image *, const char *, const char *);
    const Field *(*class_get_field_from_name)(Class *, const char *);
    const Type *(*field_get_type)(const Field *);
    void (*field_get_value)(Object *, const Field *, void *);
    void (*field_static_get_value)(const Field *, void *);
    Object *(*field_get_value_object)(const Field *, Object *);
    Class *(*object_get_class)(Object *);
    void *(*object_unbox)(Object *);
    bool (*class_is_enum)(const Class *);
    const Type *(*class_enum_basetype)(Class *);
    int (*type_get_type)(const Type *);
    char *(*type_get_name)(const Type *);
    void (*free)(void *);
    int32_t (*string_length)(String *);
    const uint16_t *(*string_chars)(String *);
};

static bool bind(void *module, struct Il2Cpp *api) {
#define LOAD(name) do { \
    api->name = (__typeof__(api->name)) dlsym(module, "il2cpp_" #name); \
    if (!api->name) return false; \
} while (0)
    LOAD(domain_get); LOAD(thread_current); LOAD(thread_attach); LOAD(thread_detach);
    LOAD(domain_get_assemblies); LOAD(assembly_get_image); LOAD(image_get_name); LOAD(class_from_name);
    LOAD(class_get_field_from_name); LOAD(field_get_type); LOAD(field_get_value);
    LOAD(field_static_get_value); LOAD(field_get_value_object);
    LOAD(object_get_class); LOAD(object_unbox); LOAD(class_is_enum); LOAD(class_enum_basetype);
    LOAD(type_get_type); LOAD(type_get_name); LOAD(free);
    LOAD(string_length); LOAD(string_chars);
#undef LOAD
    return true;
}

static const Image *find_image(struct Il2Cpp *api, Domain *domain, const char *name) {
    size_t count = 0;
    const Assembly **items = api->domain_get_assemblies(domain, &count);
    for (size_t i = 0; items && i < count; ++i) {
        const Image *image = api->assembly_get_image(items[i]);
        if (image && strcmp(api->image_get_name(image), name) == 0) return image;
    }
    return NULL;
}

static void set_string(JNIEnv *env, struct Il2Cpp *api, jobjectArray result,
                       jint position, Object *item, Class *klass, const char *name) {
    const Field *field = api->class_get_field_from_name(klass, name);
    const int string_type = 0x0e;
    if (!field || api->type_get_type(api->field_get_type(field)) != string_type) return;
    String *text = NULL;
    api->field_get_value(item, field, &text);
    if (!text) return;
    int32_t length = api->string_length(text);
    if (length < 0 || length > 4096) return;
    jstring value = (*env)->NewString(env, api->string_chars(text), length);
    if (value) (*env)->SetObjectArrayElement(env, result, position, value);
}

static int difficulty_id(struct Il2Cpp *api, Object *difficulty, Class *klass) {
    const Field *field = api->class_get_field_from_name(klass, "<ID>k__BackingField");
    if (!field) return -1;
    Object *boxed = api->field_get_value_object(field, difficulty);
    if (!boxed) return -1;
    Class *type = api->object_get_class(boxed);
    const Type *number = api->class_is_enum(type) ? api->class_enum_basetype(type) : api->field_get_type(field);
    const void *value = api->object_unbox(boxed);
    if (!number || !value) return -1;
    switch (api->type_get_type(number)) {
        case 0x04: return *(const int8_t *)value;
        case 0x05: return *(const uint8_t *)value;
        case 0x06: return *(const int16_t *)value;
        case 0x07: return *(const uint16_t *)value;
        case 0x08: return *(const int32_t *)value;
        case 0x09: {
            uint32_t id = *(const uint32_t *)value;
            return id <= 9 ? (int)id : -1;
        }
        default: return -1;
    }
}

static jobjectArray read_selection(JNIEnv *env, struct Il2Cpp *api, Domain *domain) {
    const Image *image = find_image(api, domain, "AstroDX.Runtime.dll");
    if (!image) { __android_log_write(ANDROID_LOG_DEBUG, "AdxSelection", "Runtime assembly unavailable"); return NULL; }
    Class *persistent = api->class_from_name(image, "AstroDX.Globals", "Persistent");
    if (!persistent) return NULL;
    const Field *selected = api->class_get_field_from_name(persistent, "_selectedDifficultyBacking");
    if (!selected) return NULL;
    const char expected[] = "AstroDX.Models.Settings.Reactive<AstroDX.Cache.Difficulty>";
    char *type_name = api->type_get_name(api->field_get_type(selected));
    bool compatible = type_name && strcmp(type_name, expected) == 0;
    if (type_name) api->free(type_name);
    if (!compatible) return NULL;
    Object *reactive = NULL;
    api->field_static_get_value(selected, &reactive);
    if (!reactive) return NULL;
    const Field *value = api->class_get_field_from_name(api->object_get_class(reactive), "_value");
    if (!value) return NULL;
    Object *difficulty = NULL;
    api->field_get_value(reactive, value, &difficulty);
    if (!difficulty) return NULL;
    Class *klass = api->object_get_class(difficulty);
    if (klass != api->class_from_name(image, "AstroDX.Cache", "Difficulty")) return NULL;
    const Field *parent = api->class_get_field_from_name(klass, "<ParentLevel>k__BackingField");
    if (!parent) { __android_log_write(ANDROID_LOG_DEBUG, "AdxSelection", "Parent field unavailable"); return NULL; }
    Object *level = NULL;
    api->field_get_value(difficulty, parent, &level);
    if (!level) { __android_log_write(ANDROID_LOG_DEBUG, "AdxSelection", "Selection parent is empty"); return NULL; }
    int id = difficulty_id(api, difficulty, klass);
    if (id < 0 || id > 8) { __android_log_print(ANDROID_LOG_DEBUG, "AdxSelection", "Unexpected difficulty ID: %d", id); return NULL; }
    Class *level_class = api->object_get_class(level);
    jclass strings = (*env)->FindClass(env, "java/lang/String");
    if (!strings) return NULL;
    jobjectArray result = (*env)->NewObjectArray(env, 4, strings, NULL);
    if (!result) return NULL;
    char identifier[2] = {(char)('0' + id), 0};
    (*env)->SetObjectArrayElement(env, result, 0, (*env)->NewStringUTF(env, identifier));
    set_string(env, api, result, 1, level, level_class, "relativePath");
    set_string(env, api, result, 2, level, level_class, "title");
    set_string(env, api, result, 3, level, level_class, "coverFileName");
    return result;
}

struct StartApi {
    const Method *(*class_get_methods)(Class *, void **);
    const Method *(*class_get_method_from_name)(Class *, const char *, int);
    const char *(*method_get_name)(const Method *);
    uint32_t (*method_get_param_count)(const Method *);
    const Type *(*method_get_param)(const Method *, uint32_t);
    Object *(*method_get_object)(const Method *, Class *);
    const Type *(*class_get_type)(Class *);
    Object *(*type_get_object)(const Type *);
    Object *(*runtime_invoke)(const Method *, void *, void **, Object **);
};

static bool bind_start(void *module, struct StartApi *api) {
#define LOAD(name) do { \
    api->name = (__typeof__(api->name)) dlsym(module, "il2cpp_" #name); \
    if (!api->name) return false; \
} while (0)
    LOAD(class_get_methods); LOAD(class_get_method_from_name);
    LOAD(method_get_name); LOAD(method_get_param_count); LOAD(method_get_param);
    LOAD(method_get_object); LOAD(class_get_type); LOAD(type_get_object); LOAD(runtime_invoke);
#undef LOAD
    return true;
}

static bool type_is(struct Il2Cpp *api, const Type *type, const char *expected) {
    if (!type) return false;
    char *name = api->type_get_name(type);
    bool matches = name && strcmp(name, expected) == 0;
    if (name) api->free(name);
    return matches;
}

static const Method *delegate_factory(struct Il2Cpp *api, struct StartApi *start, Class *klass) {
    void *iterator = NULL;
    const Method *method;
    while ((method = start->class_get_methods(klass, &iterator))) {
        if (strcmp(start->method_get_name(method), "CreateDelegate") == 0
                && start->method_get_param_count(method) == 3
                && type_is(api, start->method_get_param(method, 0), "System.Type")
                && type_is(api, start->method_get_param(method, 1), "System.Object")
                && type_is(api, start->method_get_param(method, 2), "System.Reflection.MethodInfo")) return method;
    }
    return NULL;
}

static bool same_string(JNIEnv *env, jstring left, jstring right) {
    if (!left || !right) return false;
    jsize size = (*env)->GetStringLength(env, left);
    if (size != (*env)->GetStringLength(env, right)) return false;
    const jchar *a = (*env)->GetStringChars(env, left, NULL);
    const jchar *b = (*env)->GetStringChars(env, right, NULL);
    bool equal = a && b && memcmp(a, b, (size_t)size * sizeof(jchar)) == 0;
    if (a) (*env)->ReleaseStringChars(env, left, a);
    if (b) (*env)->ReleaseStringChars(env, right, b);
    return equal;
}

static bool schedule_original_start(JNIEnv *env, struct Il2Cpp *api, struct StartApi *start,
                                    Domain *domain, jstring expected_path, jint expected_id) {
    jobjectArray selected = read_selection(env, api, domain);
    if (!selected || expected_id < 1 || expected_id > 8) return false;
    char id[2] = {(char)('0' + expected_id), 0};
    jstring current_id = (*env)->GetObjectArrayElement(env, selected, 0);
    jstring path = (*env)->GetObjectArrayElement(env, selected, 1);
    if (!same_string(env, path, expected_path) ||
            !same_string(env, current_id, (*env)->NewStringUTF(env, id))) return false;

    const Image *game = find_image(api, domain, "AstroDX.Runtime.dll");
    const Image *core = find_image(api, domain, "mscorlib.dll");
    const Image *tasks = find_image(api, domain, "UniTask.dll");
    if (!game || !core || !tasks) return false;
    Class *screen = api->class_from_name(game, "AstroDX.Hub.LevelSelection", "LevelSelectionScreen");
    Class *action = api->class_from_name(core, "System", "Action");
    Class *delegate = api->class_from_name(core, "System", "Delegate");
    Class *loop = api->class_from_name(tasks, "Cysharp.Threading.Tasks", "PlayerLoopHelper");
    if (!screen || !action || !delegate || !loop) return false;
    const Field *instance_field = api->class_get_field_from_name(screen, "<Instance>k__BackingField");
    const Method *start_game = start->class_get_method_from_name(screen, "StartGame", 0);
    const Method *create = delegate_factory(api, start, delegate);
    const Method *add = start->class_get_method_from_name(loop, "AddContinuation", 2);
    if (!instance_field || !start_game || !create || !add) return false;
    Object *instance = NULL;
    api->field_static_get_value(instance_field, &instance);
    if (!instance) return false;

    Object *action_type = start->type_get_object(start->class_get_type(action));
    Object *start_info = start->method_get_object(start_game, screen);
    if (!action_type || !start_info) return false;
    Object *exception = NULL;
    void *delegate_args[] = {action_type, instance, start_info};
    Object *callback = start->runtime_invoke(create, NULL, delegate_args, &exception);
    if (!callback || exception) return false;
    // The shipped UniTask PlayerLoopTiming.Update is 8.
    int32_t update = 8;
    void *continuation_args[] = {&update, callback};
    start->runtime_invoke(add, NULL, continuation_args, &exception);
    return exception == NULL;
}

JNIEXPORT jstring JNICALL Java_io_chartroom_adxpatch_OriginalSelection_storagePathNative(JNIEnv *env, jclass type) {
    (void)type;
    void *module = dlopen("libil2cpp.so", RTLD_NOW | RTLD_NOLOAD);
    if (!module) return NULL;
    struct Il2Cpp api;
    struct StartApi calls;
    jstring result = NULL;
    if (bind(module, &api) && bind_start(module, &calls)) {
        Domain *domain = api.domain_get();
        if (domain) {
            Thread *thread = api.thread_current();
            bool attach = thread == NULL;
            if (attach) thread = api.thread_attach(domain);
            if (thread) {
                const Image *image = find_image(&api, domain, "UnityEngine.CoreModule.dll");
                Class *application = image ? api.class_from_name(image, "UnityEngine", "Application") : NULL;
                const Method *getter = application
                        ? calls.class_get_method_from_name(application, "get_persistentDataPath", 0) : NULL;
                Object *exception = NULL;
                String *path = getter ? (String *)calls.runtime_invoke(getter, NULL, NULL, &exception) : NULL;
                if (path && !exception) {
                    int32_t length = api.string_length(path);
                    if (length > 0 && length <= 4096) result = (*env)->NewString(env, api.string_chars(path), length);
                }
                if (attach) api.thread_detach(thread);
            }
        }
    }
    dlclose(module);
    return result;
}

JNIEXPORT jobjectArray JNICALL Java_io_chartroom_adxpatch_OriginalSelection_readNative(JNIEnv *env, jclass type) {
    (void)type;
    void *module = dlopen("libil2cpp.so", RTLD_NOW | RTLD_NOLOAD);
    if (!module) { __android_log_print(ANDROID_LOG_DEBUG, "AdxSelection", "IL2CPP module: %s", dlerror()); return NULL; }
    struct Il2Cpp api;
    jobjectArray result = NULL;
    if (bind(module, &api)) {
        Domain *domain = api.domain_get();
        if (domain) {
            Thread *thread = api.thread_current();
            bool attach = thread == NULL;
            if (attach) thread = api.thread_attach(domain);
            if (thread) {
                result = read_selection(env, &api, domain);
                if (attach) api.thread_detach(thread);
            }
        }
    }
    dlclose(module);
    return result;
}

JNIEXPORT jboolean JNICALL Java_io_chartroom_adxpatch_OriginalSelection_startNative(
        JNIEnv *env, jclass type, jstring relative_path, jint id) {
    (void)type;
    void *module = dlopen("libil2cpp.so", RTLD_NOW | RTLD_NOLOAD);
    if (!module) return JNI_FALSE;
    struct Il2Cpp api;
    struct StartApi start;
    bool scheduled = false;
    if (bind(module, &api) && bind_start(module, &start)) {
        Domain *domain = api.domain_get();
        if (domain) {
            Thread *thread = api.thread_current();
            bool attach = thread == NULL;
            if (attach) thread = api.thread_attach(domain);
            if (thread) {
                scheduled = schedule_original_start(env, &api, &start, domain, relative_path, id);
                if (attach) api.thread_detach(thread);
            }
        }
    }
    dlclose(module);
    return scheduled ? JNI_TRUE : JNI_FALSE;
}

struct LibraryApi {
    Class *(*class_get_parent)(Class *);
    String *(*string_new_utf16)(const uint16_t *, int32_t);
};

static bool bind_library(void *module, struct LibraryApi *api) {
    api->class_get_parent = (__typeof__(api->class_get_parent)) dlsym(module, "il2cpp_class_get_parent");
    api->string_new_utf16 = (__typeof__(api->string_new_utf16)) dlsym(module, "il2cpp_string_new_utf16");
    return api->class_get_parent && api->string_new_utf16;
}

static Object *read_object_field(struct Il2Cpp *api, Object *instance, Class *klass, const char *name) {
    if (!klass) return NULL;
    const Field *field = api->class_get_field_from_name(klass, name);
    if (!field) return NULL;
    if (instance) return api->field_get_value_object(field, instance);
    Object *value = NULL;
    api->field_static_get_value(field, &value);
    return value;
}

static const Method *find_method(struct StartApi *calls, struct LibraryApi *lib,
                                 Class *klass, const char *name, int argc) {
    for (Class *cursor = klass; cursor; cursor = lib->class_get_parent(cursor)) {
        const Method *method = calls->class_get_method_from_name(cursor, name, argc);
        if (method) return method;
    }
    return NULL;
}

static const Method *find_indexer(struct Il2Cpp *api, struct StartApi *calls, struct LibraryApi *lib,
                                  Class *klass, const char *name, const char *key_type, int argc) {
    for (Class *cursor = klass; cursor; cursor = lib->class_get_parent(cursor)) {
        void *iterator = NULL;
        const Method *method;
        while ((method = calls->class_get_methods(cursor, &iterator))) {
            if (strcmp(calls->method_get_name(method), name) == 0
                    && calls->method_get_param_count(method) == (uint32_t)argc
                    && type_is(api, calls->method_get_param(method, 0), key_type)) return method;
        }
    }
    return NULL;
}

static Object *invoke_member(struct Il2Cpp *api, struct StartApi *calls, struct LibraryApi *lib,
                              Object *instance, const char *name, int argc, void **args) {
    if (!instance) return NULL;
    const Method *method = find_method(calls, lib, api->object_get_class(instance), name, argc);
    if (!method) return NULL;
    Object *exception = NULL;
    Object *result = calls->runtime_invoke(method, instance, args, &exception);
    return exception ? NULL : result;
}

static bool invoke_void(struct Il2Cpp *api, struct StartApi *calls, struct LibraryApi *lib,
                         Object *instance, const char *name, int argc, void **args) {
    if (!instance) return false;
    const Method *method = find_method(calls, lib, api->object_get_class(instance), name, argc);
    if (!method) return false;
    Object *exception = NULL;
    calls->runtime_invoke(method, instance, args, &exception);
    return !exception;
}

static bool boxed_true(struct Il2Cpp *api, Object *value) {
    const bool *unboxed = value ? api->object_unbox(value) : NULL;
    return unboxed && *unboxed;
}

static Object *lookup_level(struct Il2Cpp *api, struct StartApi *calls, struct LibraryApi *lib,
                             Class *library, const uint16_t *path, int length) {
    Object *instance = read_object_field(api, NULL, library, "<Instance>k__BackingField");
    Object *index = instance ? read_object_field(api, instance, library, "<LevelMetadata>k__BackingField") : NULL;
    if (!index) return NULL;
    const Method *get = find_indexer(api, calls, lib, api->object_get_class(index), "TryGetValue", "System.String", 2);
    if (!get) return NULL;
    String *key = lib->string_new_utf16(path, length);
    Object *value = NULL, *exception = NULL;
    void *args[] = {key, &value};
    return boxed_true(api, calls->runtime_invoke(get, index, args, &exception)) && !exception ? value : NULL;
}

static Object *matching_difficulty(struct Il2Cpp *api, struct StartApi *calls, struct LibraryApi *lib,
                                   Class *expected, Object *options, int desired) {
    if (!options) return NULL;
    Class *type = api->object_get_class(options);
    const Method *get = find_indexer(api, calls, lib, type, "TryGetValue", "System.Int32", 2);
    if (get) {
        Object *result = NULL, *exception = NULL;
        void *args[] = {&desired, &result};
        Object *found = calls->runtime_invoke(get, options, args, &exception);
        if (!exception && boxed_true(api, found) && result && api->object_get_class(result) == expected) {
            return difficulty_id(api, result, expected) == desired ? result : NULL;
        }
        return NULL;
    }
    Object *count = invoke_member(api, calls, lib, options, "get_Count", 0, NULL);
    const char *accessor = "get_Item";
    if (!count) {
        count = invoke_member(api, calls, lib, options, "get_Length", 0, NULL);
        accessor = "GetValue";
    }
    if (!count) return NULL;
    int32_t length = *(const int32_t *)api->object_unbox(count);
    if (length < 0 || length > 16) return NULL;
    get = find_indexer(api, calls, lib, type, accessor, "System.Int32", 1);
    if (!get) return NULL;
    for (int32_t i = 0; i < length; ++i) {
        void *args[] = {&i};
        Object *exception = NULL;
        Object *item = calls->runtime_invoke(get, options, args, &exception);
        if (!exception && item && api->object_get_class(item) == expected && difficulty_id(api, item, expected) == desired) return item;
    }
    return NULL;
}

// Query live settings on every gate, including the last countdown callback.
// Do not persist changes to single-player settings. Unknown state is not permission.
static bool mods_off(struct Il2Cpp *api, struct StartApi *calls, struct LibraryApi *lib, const Image *game) {
    Class *type = api->class_from_name(game, "AstroDX.GameSettings", "Settings");
    if (!type) return false;
    const Method *current = find_method(calls, lib, type, "get_Default", 0);
    if (!current) return false;
    Object *error = NULL;
    Object *settings = calls->runtime_invoke(current, NULL, NULL, &error);
    if (error || !settings) return false;
    Object *mods = invoke_member(api, calls, lib, settings, "get_Mods", 0, NULL);
    const char *names[] = {"get_Auto", "get_Speed", "get_Flashlight", "get_LifeDrain", "get_Mirror"};
    for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); ++i) {
        Object *mod = invoke_member(api, calls, lib, mods, names[i], 0, NULL);
        Object *active = invoke_member(api, calls, lib, mod, "get_Enabled", 0, NULL);
        if (!active || boxed_true(api, active)) return false;
    }
    return true;
}

static bool original_library_operation(JNIEnv *env, struct Il2Cpp *api, struct StartApi *calls,
                                       struct LibraryApi *lib, Domain *domain, jstring relative_path, jint id) {
    const Image *game = find_image(api, domain, "AstroDX.Runtime.dll");
    if (!game) return false;
    if (!relative_path && id == -1) return mods_off(api, calls, lib, game);
    Class *screen = api->class_from_name(game, "AstroDX.Hub.LevelSelection", "LevelSelectionScreen");
    Object *view = read_object_field(api, NULL, screen, "<Instance>k__BackingField");
    if (!boxed_true(api, invoke_member(api, calls, lib, view, "get_isActiveAndEnabled", 0, NULL))) {
        if (!relative_path) __android_log_write(ANDROID_LOG_DEBUG, "AdxSelection", "Original song selection screen inactive");
        return false;
    }
    if (!relative_path) {
        Object *button = read_object_field(api, view, screen, "reloadButton");
        Class *button_type = api->class_from_name(game, "AstroDX.Hub.Components", "ActionButton");
        if (!button || api->object_get_class(button) != button_type) return false;
        Object *listener = read_object_field(api, button, button_type, "click");
        bool refreshed = invoke_void(api, calls, lib, listener, "Invoke", 0, NULL);
        __android_log_write(ANDROID_LOG_DEBUG, "AdxSelection", refreshed ? "Invoked original refresh button"
                : "Original refresh listener unavailable");
        return refreshed;
    }
    int length = (*env)->GetStringLength(env, relative_path);
    uint16_t path[4096];
    if (length < 1 || length >= (int)(sizeof(path) / sizeof(path[0]))) return false;
    (*env)->GetStringRegion(env, relative_path, 0, length, path);
    if ((*env)->ExceptionCheck(env)) return false;
    Class *library = api->class_from_name(game, "AstroDX.Cache", "DataLibrary");
    Class *level_class = api->class_from_name(game, "AstroDX.Cache", "Level");
    Class *difficulty_class = api->class_from_name(game, "AstroDX.Cache", "Difficulty");
    if (!library || !level_class || !difficulty_class) return false;
    Object *level = lookup_level(api, calls, lib, library, path, length);
    bool cold = !level;
    if (cold) {
        // Mirror the per-folder loader. Never enumerate or reload playlists here.
        const Method *create = find_indexer(api, calls, lib, level_class,
                                            "FromRelativePath", "System.String", 1);
        if (!create) return false;
        String *key = lib->string_new_utf16(path, length);
        if (!key) return false;
        Object *exception = NULL;
        void *args[] = {key};
        level = calls->runtime_invoke(create, NULL, args, &exception);
        if (exception || !level || api->object_get_class(level) != level_class
                || !invoke_void(api, calls, lib, level, "Update", 0, NULL)) {
            __android_log_write(ANDROID_LOG_WARN, "AdxSelection", "Single chart load failed");
            return false;
        }
        __android_log_write(ANDROID_LOG_DEBUG, "AdxSelection", "Loaded single chart");
    }
    if (api->object_get_class(level) != level_class) return false;
    Object *options = read_object_field(api, level, level_class, "<Difficulties>k__BackingField");
    Object *difficulty = matching_difficulty(api, calls, lib, difficulty_class, options, id);
    if (!difficulty) {
        __android_log_write(ANDROID_LOG_VERBOSE, "AdxSelection", "Requested difficulty unavailable in original library");
        return false;
    }
    if (cold) {
        // The picker resolves the selected difficulty through this index. Only
        // register a fully parsed level after the requested difficulty is found.
        Object *instance = read_object_field(api, NULL, library, "<Instance>k__BackingField");
        Object *index = instance ? read_object_field(api, instance, library, "<LevelMetadata>k__BackingField") : NULL;
        if (!index) return false;
        Class *type = api->object_get_class(index);
        const Method *add = find_indexer(api, calls, lib, type, "TryAdd", "System.String", 2);
        if (!add) add = find_indexer(api, calls, lib, type, "Add", "System.String", 2);
        if (!add) add = find_indexer(api, calls, lib, type, "set_Item", "System.String", 2);
        if (!add || lookup_level(api, calls, lib, library, path, length)) return false;
        String *key = lib->string_new_utf16(path, length);
        if (!key) return false;
        Object *error = NULL;
        void *pair[] = {key, level};
        calls->runtime_invoke(add, index, pair, &error);
        if (error || lookup_level(api, calls, lib, library, path, length) != level) return false;
    }
    Object *reactive = read_object_field(api, NULL, api->class_from_name(game, "AstroDX.Globals", "Persistent"),
                                         "_selectedDifficultyBacking");
    if (reactive && read_object_field(api, reactive, api->object_get_class(reactive), "_value") == difficulty) return true;
    void *args[] = {difficulty};
    const Method *select = find_indexer(api, calls, lib, screen, "Select", "AstroDX.Cache.Difficulty", 1);
    if (!select) return false;
    Object *error = NULL;
    calls->runtime_invoke(select, NULL, args, &error);
    bool selected = !error;
    if (selected) __android_log_print(ANDROID_LOG_DEBUG, "AdxSelection", "Selected original difficulty %d", id);
    return selected;
}

static jboolean run_library_operation(JNIEnv *env, jstring relative_path, jint id) {
    void *module = dlopen("libil2cpp.so", RTLD_NOW | RTLD_NOLOAD);
    if (!module) {
        __android_log_write(ANDROID_LOG_DEBUG, "AdxSelection", "Library operation could not load managed runtime exports");
        return JNI_FALSE;
    }
    struct Il2Cpp api;
    struct StartApi calls;
    struct LibraryApi library;
    bool succeeded = false;
    if (bind(module, &api) && bind_start(module, &calls) && bind_library(module, &library)) {
        Domain *domain = api.domain_get();
        if (domain) {
            Thread *thread = api.thread_current();
            bool attach = thread == NULL;
            if (attach) thread = api.thread_attach(domain);
            if (thread) {
                succeeded = original_library_operation(env, &api, &calls, &library, domain, relative_path, id);
                if (attach) api.thread_detach(thread);
            }
        }
    } else __android_log_write(ANDROID_LOG_DEBUG, "AdxSelection", "Library operation runtime export unavailable");
    dlclose(module);
    return succeeded ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_io_chartroom_adxpatch_OriginalSelection_refreshNative(JNIEnv *env, jclass type) {
    (void)type;
    return run_library_operation(env, NULL, 0);
}

JNIEXPORT jboolean JNICALL Java_io_chartroom_adxpatch_OriginalSelection_modsOffNative(JNIEnv *env, jclass type) {
    (void)type;
    return run_library_operation(env, NULL, -1);
}

JNIEXPORT jboolean JNICALL Java_io_chartroom_adxpatch_OriginalSelection_selectNative(
        JNIEnv *env, jclass type, jstring relative_path, jint id) {
    (void)type;
    return relative_path && id >= 1 && id <= 8 && run_library_operation(env, relative_path, id);
}

static Object *find_scene_component(struct Il2Cpp *api, struct StartApi *calls, struct LibraryApi *lib,
                                    Domain *domain, const char *space, const char *name, bool include_inactive) {
    const Image *engine = find_image(api, domain, "UnityEngine.CoreModule.dll");
    const Image *game = find_image(api, domain, "AstroDX.Runtime.dll");
    Class *unity_object = engine ? api->class_from_name(engine, "UnityEngine", "Object") : NULL;
    Class *component = game ? api->class_from_name(game, space, name) : NULL;
    const Method *find = find_indexer(api, calls, lib, unity_object, "FindFirstObjectByType", "System.Type", 2);
    if (!find || !component) return NULL;
    int32_t visibility = include_inactive ? 1 : 0;
    void *args[] = {calls->type_get_object(calls->class_get_type(component)), &visibility};
    Object *exception = NULL;
    Object *found = calls->runtime_invoke(find, NULL, args, &exception);
    return exception ? NULL : found;
}

static bool restart_controls_unavailable(const char *stage) {
    static const char *last_stage;
    if (stage != last_stage) {
        last_stage = stage;
        __android_log_write(ANDROID_LOG_DEBUG, "AdxSelection", stage);
    }
    return false;
}

static bool set_round_restart(struct Il2Cpp *api, struct StartApi *calls, struct LibraryApi *lib,
                              Domain *domain, bool block) {
    // These paths are the stock pause overlay's persistent RestartGame and EnablePracticeMode bindings.
    static int32_t locked_overlay;
    static bool changed[2];
    Object *overlay = find_scene_component(api, calls, lib, domain, "AstroDX.Gameplay.UI.Overlays",
                                          "PauseOverlay", true);
    if (!overlay) {
        if (block) return restart_controls_unavailable("Waiting for the original pause overlay");
        locked_overlay = 0;
        return true;
    }
    Object *boxed_id = invoke_member(api, calls, lib, overlay, "GetInstanceID", 0, NULL);
    int32_t *id = boxed_id ? api->object_unbox(boxed_id) : NULL;
    if (!id) return restart_controls_unavailable("Original pause overlay instance ID unavailable");
    if (!block && locked_overlay != *id) {
        locked_overlay = 0;
        return true;
    }
    if (block && locked_overlay != *id) {
        locked_overlay = *id;
        memset(changed, 0, sizeof(changed));
    }
    Object *root = invoke_member(api, calls, lib, overlay, "get_transform", 0, NULL);
    const uint16_t retry[] = u"Menu/Retry";
    const uint16_t practice[] = u"Menu/Practice";
    const uint16_t *paths[] = {retry, practice};
    const int lengths[] = {sizeof(retry) / sizeof(uint16_t) - 1, sizeof(practice) / sizeof(uint16_t) - 1};
    bool success = true;
    for (unsigned i = 0; i < sizeof(paths) / sizeof(paths[0]); ++i) {
        if (!block && !changed[i]) continue;
        void *args[] = {lib->string_new_utf16(paths[i], lengths[i])};
        Object *transform = invoke_member(api, calls, lib, root, "Find", 1, args);
        Object *button = invoke_member(api, calls, lib, transform, "get_gameObject", 0, NULL);
        Object *active = invoke_member(api, calls, lib, button, "get_activeSelf", 0, NULL);
        if (!active) {
            success = false;
        } else if (boxed_true(api, active) == block) {
            bool visible = !block;
            void *set_args[] = {&visible};
            if (invoke_void(api, calls, lib, button, "SetActive", 1, set_args)) changed[i] = block;
            else success = false;
        }
    }
    if (!success) return restart_controls_unavailable("Original pause controls unavailable");
    if (!block) locked_overlay = 0;
    __android_log_write(ANDROID_LOG_DEBUG, "AdxSelection", block
            ? "Round restart disabled in the original pause menu"
            : "Original pause menu restored");
    return true;
}

static bool return_from_results(struct Il2Cpp *api, struct StartApi *calls, struct LibraryApi *lib, Domain *domain) {
    Object *screen = find_scene_component(api, calls, lib, domain, "AstroDX.Results", "ResultsManager", false);
    return invoke_void(api, calls, lib, screen, "OnNextClicked", 0, NULL);
}

static jboolean run_round_ui_operation(bool show_library, bool block) {
    void *module = dlopen("libil2cpp.so", RTLD_NOW | RTLD_NOLOAD);
    if (!module) return JNI_FALSE;
    struct Il2Cpp api;
    struct StartApi calls;
    struct LibraryApi library;
    bool succeeded = false;
    if (bind(module, &api) && bind_start(module, &calls) && bind_library(module, &library)) {
        Domain *domain = api.domain_get();
        if (domain) {
            Thread *thread = api.thread_current();
            bool attach = thread == NULL;
            if (attach) thread = api.thread_attach(domain);
            if (thread) {
                succeeded = show_library ? return_from_results(&api, &calls, &library, domain)
                                         : set_round_restart(&api, &calls, &library, domain, block);
                if (attach) api.thread_detach(thread);
            }
        }
    }
    dlclose(module);
    return succeeded ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_io_chartroom_adxpatch_OriginalSelection_blockRoundRestartNative(
        JNIEnv *env, jclass type, jboolean block) {
    (void)env;
    (void)type;
    return run_round_ui_operation(false, block);
}

JNIEXPORT jboolean JNICALL Java_io_chartroom_adxpatch_OriginalSelection_returnFromResultsNative(
        JNIEnv *env, jclass type) {
    (void)env;
    (void)type;
    return run_round_ui_operation(true, false);
}

#include "telemetry.inc"
