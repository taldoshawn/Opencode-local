// N-API front end for pty.c. Used by the Node 24 runtime (ARM32 and test ABIs,
// where bun:ffi is unavailable); the Bun runtime keeps the raw libocpty.so.
// Loaded with process.dlopen from nativeLibraryDir; all helpers are stable
// N-API v1-v4 calls so the addon only links against the Node executable.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#define NAPI_VERSION 8
#include <node_api.h>
#include <stdint.h>
#include <stddef.h>
#include "pty.c"

static void *ptr_arg(napi_env env, napi_value value, size_t *size) {
    napi_valuetype type;
    if (size) *size = 0;
    if (napi_typeof(env, value, &type) != napi_ok) return NULL;
    if (type == napi_number) {
        double number = 0;
        if (napi_get_value_double(env, value, &number) != napi_ok) return NULL;
        return (void *)(uintptr_t)(uint64_t)number;
    }
    if (type == napi_external) {
        void *data = NULL;
        if (napi_get_value_external(env, value, &data) != napi_ok) return NULL;
        return data;
    }
    bool is_typedarray = false;
    if (napi_is_typedarray(env, value, &is_typedarray) == napi_ok && is_typedarray) {
        napi_typedarray_type kind;
        size_t length = 0, offset = 0;
        void *data = NULL;
        napi_value buffer;
        if (napi_get_typedarray_info(env, value, &kind, &length, &data, &buffer, &offset) != napi_ok) return NULL;
        if (size) *size = length;
        return data;
    }
    bool is_buffer = false;
    if (napi_is_buffer(env, value, &is_buffer) == napi_ok && is_buffer) {
        void *data = NULL;
        size_t length = 0;
        if (napi_get_buffer_info(env, value, &data, &length) != napi_ok) return NULL;
        if (size) *size = length;
        return data;
    }
    bool is_arraybuffer = false;
    if (napi_is_arraybuffer(env, value, &is_arraybuffer) == napi_ok && is_arraybuffer) {
        void *data = NULL;
        size_t length = 0;
        if (napi_get_arraybuffer_info(env, value, &data, &length) != napi_ok) return NULL;
        if (size) *size = length;
        return data;
    }
    return NULL;
}

static napi_value int32_value(napi_env env, int value) {
    napi_value out = NULL;
    napi_create_int32(env, value, &out);
    return out;
}

static napi_value fail(napi_env env, const char *message) {
    napi_throw_type_error(env, NULL, message);
    return NULL;
}

static napi_value js_spawn(napi_env env, napi_callback_info info) {
    size_t argc = 9;
    napi_value argv[9];
    if (napi_get_cb_info(env, info, &argc, argv, NULL, NULL) != napi_ok || argc < 9) {
        return fail(env, "oc_spawn expects 9 arguments");
    }
    const char *file = (const char *)ptr_arg(env, argv[0], NULL);
    const char *cwd = (const char *)ptr_arg(env, argv[1], NULL);
    char *args = (char *)ptr_arg(env, argv[2], NULL);
    int32_t args_size = 0, env_size = 0, cols = 0, rows = 0;
    char *envp = (char *)ptr_arg(env, argv[4], NULL);
    int32_t *master_out = (int32_t *)ptr_arg(env, argv[8], NULL);
    if (napi_get_value_int32(env, argv[3], &args_size) != napi_ok ||
        napi_get_value_int32(env, argv[5], &env_size) != napi_ok ||
        napi_get_value_int32(env, argv[6], &cols) != napi_ok ||
        napi_get_value_int32(env, argv[7], &rows) != napi_ok) {
        return fail(env, "oc_spawn expects numeric sizes and terminal dimensions");
    }
    if (!file || !cwd || !args || !envp || !master_out) {
        return fail(env, "oc_spawn received an empty argument buffer");
    }
    int result = oc_spawn(file, cwd, args, args_size, envp, env_size, cols, rows, master_out);
    return int32_value(env, result);
}

static napi_value js_read(napi_env env, napi_callback_info info) {
    size_t argc = 3;
    napi_value argv[3];
    if (napi_get_cb_info(env, info, &argc, argv, NULL, NULL) != napi_ok || argc < 3) {
        return fail(env, "oc_read expects 3 arguments");
    }
    int32_t fd = 0, size = 0;
    void *buffer = ptr_arg(env, argv[1], NULL);
    if (napi_get_value_int32(env, argv[0], &fd) != napi_ok || napi_get_value_int32(env, argv[2], &size) != napi_ok) {
        return fail(env, "oc_read expects (fd, buffer, size)");
    }
    if (!buffer || size < 0) return fail(env, "oc_read received an invalid buffer");
    return int32_value(env, oc_read(fd, buffer, size));
}

static napi_value js_write(napi_env env, napi_callback_info info) {
    size_t argc = 3;
    napi_value argv[3];
    if (napi_get_cb_info(env, info, &argc, argv, NULL, NULL) != napi_ok || argc < 3) {
        return fail(env, "oc_write expects 3 arguments");
    }
    int32_t fd = 0, size = 0;
    const void *buffer = ptr_arg(env, argv[1], NULL);
    if (napi_get_value_int32(env, argv[0], &fd) != napi_ok || napi_get_value_int32(env, argv[2], &size) != napi_ok) {
        return fail(env, "oc_write expects (fd, buffer, size)");
    }
    if (!buffer || size < 0) return fail(env, "oc_write received an invalid buffer");
    return int32_value(env, oc_write(fd, buffer, size));
}

static napi_value js_resize(napi_env env, napi_callback_info info) {
    size_t argc = 3;
    napi_value argv[3];
    if (napi_get_cb_info(env, info, &argc, argv, NULL, NULL) != napi_ok || argc < 3) {
        return fail(env, "oc_resize expects 3 arguments");
    }
    int32_t fd = 0, cols = 0, rows = 0;
    if (napi_get_value_int32(env, argv[0], &fd) != napi_ok ||
        napi_get_value_int32(env, argv[1], &cols) != napi_ok ||
        napi_get_value_int32(env, argv[2], &rows) != napi_ok) {
        return fail(env, "oc_resize expects integers");
    }
    return int32_value(env, oc_resize(fd, cols, rows));
}

static napi_value js_wait(napi_env env, napi_callback_info info) {
    size_t argc = 2;
    napi_value argv[2];
    if (napi_get_cb_info(env, info, &argc, argv, NULL, NULL) != napi_ok || argc < 2) {
        return fail(env, "oc_wait expects 2 arguments");
    }
    int32_t pid = 0;
    int32_t *status = (int32_t *)ptr_arg(env, argv[1], NULL);
    if (napi_get_value_int32(env, argv[0], &pid) != napi_ok) return fail(env, "oc_wait expects a pid");
    if (!status) return fail(env, "oc_wait received an invalid status pointer");
    return int32_value(env, oc_wait(pid, status));
}

static napi_value js_signal(napi_env env, napi_callback_info info) {
    size_t argc = 2;
    napi_value argv[2];
    if (napi_get_cb_info(env, info, &argc, argv, NULL, NULL) != napi_ok || argc < 2) {
        return fail(env, "oc_signal expects 2 arguments");
    }
    int32_t pid = 0, sig = 0;
    if (napi_get_value_int32(env, argv[0], &pid) != napi_ok || napi_get_value_int32(env, argv[1], &sig) != napi_ok) {
        return fail(env, "oc_signal expects integers");
    }
    return int32_value(env, oc_signal(pid, sig));
}

static napi_value js_signal_foreground(napi_env env, napi_callback_info info) {
    size_t argc = 2;
    napi_value argv[2];
    if (napi_get_cb_info(env, info, &argc, argv, NULL, NULL) != napi_ok || argc < 2) {
        return fail(env, "oc_signal_foreground expects 2 arguments");
    }
    int32_t fd = 0, sig = 0;
    if (napi_get_value_int32(env, argv[0], &fd) != napi_ok || napi_get_value_int32(env, argv[1], &sig) != napi_ok) {
        return fail(env, "oc_signal_foreground expects integers");
    }
    return int32_value(env, oc_signal_foreground(fd, sig));
}

static napi_value js_close(napi_env env, napi_callback_info info) {
    size_t argc = 1;
    napi_value argv[1];
    if (napi_get_cb_info(env, info, &argc, argv, NULL, NULL) != napi_ok || argc < 1) {
        return fail(env, "oc_close expects 1 argument");
    }
    int32_t fd = 0;
    if (napi_get_value_int32(env, argv[0], &fd) != napi_ok) return fail(env, "oc_close expects an integer");
    return int32_value(env, oc_close(fd));
}

NAPI_MODULE_INIT() {
    napi_property_descriptor properties[] = {
        {"oc_spawn", NULL, js_spawn, NULL, NULL, NULL, napi_default, NULL},
        {"oc_read", NULL, js_read, NULL, NULL, NULL, napi_default, NULL},
        {"oc_write", NULL, js_write, NULL, NULL, NULL, napi_default, NULL},
        {"oc_resize", NULL, js_resize, NULL, NULL, NULL, napi_default, NULL},
        {"oc_wait", NULL, js_wait, NULL, NULL, NULL, napi_default, NULL},
        {"oc_signal", NULL, js_signal, NULL, NULL, NULL, napi_default, NULL},
        {"oc_signal_foreground", NULL, js_signal_foreground, NULL, NULL, NULL, napi_default, NULL},
        {"oc_close", NULL, js_close, NULL, NULL, NULL, napi_default, NULL},
    };
    napi_status status = napi_define_properties(env, exports, sizeof(properties) / sizeof(properties[0]), properties);
    if (status != napi_ok) {
        napi_throw_error(env, NULL, "Could not register PTY functions");
        return NULL;
    }
    return exports;
}
