#include <jni.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdatomic.h>
#include <stdlib.h>

/*
 * The upstream quickjs-wrapper 3.2.3 AAR does not expose an interrupt API on
 * QuickJSContext, but its bundled libquickjs-android-wrapper.so exports the
 * standard QuickJS C entry point JS_SetInterruptHandler. We resolve the symbol
 * at runtime so this tiny JNI glue has no link-time dependency on the AAR's .so
 * and works with whatever wrapper artifact is packaged into the app.
 *
 * Signature in the bundled Bellard QuickJS fork:
 *   typedef int JSInterruptHandler(void *rt, void *opaque);
 *   void JS_SetInterruptHandler(void *rt, JSInterruptHandler *cb, void *opaque);
 * The handler is called on the JS thread while bytecode executes; the opaque
 * pointer is the only argument we need, so the first argument type is left
 * opaque for compatibility with both Bellard and quickjs-ng variants.
 */
typedef int (*js_interrupt_handler)(void *runtime_or_context, void *opaque);
typedef void (*js_set_interrupt_handler)(void *runtime, js_interrupt_handler cb, void *opaque);

typedef struct {
    atomic_int interrupted;
} interrupt_state;

static js_set_interrupt_handler resolve_setter(void) {
    static js_set_interrupt_handler cached = NULL;
    if (cached != NULL) return cached;

    void *symbol = dlsym(RTLD_DEFAULT, "JS_SetInterruptHandler");
    if (symbol == NULL) {
        void *handle = dlopen("libquickjs-android-wrapper.so", RTLD_NOW);
        if (handle != NULL) {
            symbol = dlsym(handle, "JS_SetInterruptHandler");
        }
    }
    if (symbol != NULL) {
        cached = (js_set_interrupt_handler) symbol;
    }
    return cached;
}

static int interrupt_callback(void *runtime_or_context, void *opaque) {
    (void) runtime_or_context;
    interrupt_state *state = (interrupt_state *) opaque;
    if (state == NULL) return 0;
    return atomic_load_explicit(&state->interrupted, memory_order_relaxed) != 0 ? 1 : 0;
}

JNIEXPORT jlong JNICALL
Java_me_rerere_common_quickjs_QuickJSInterrupt_nativeInstall(
        JNIEnv *env, jobject thiz, jlong runtime_ptr) {
    (void) env;
    (void) thiz;
    if (runtime_ptr == 0) return 0;

    js_set_interrupt_handler setter = resolve_setter();
    if (setter == NULL) return 0;

    interrupt_state *state = (interrupt_state *) calloc(1, sizeof(interrupt_state));
    if (state == NULL) return 0;
    atomic_init(&state->interrupted, 0);
    setter((void *) (intptr_t) runtime_ptr, interrupt_callback, state);
    return (jlong) (intptr_t) state;
}

JNIEXPORT void JNICALL
Java_me_rerere_common_quickjs_QuickJSInterrupt_nativeRequestInterrupt(
        JNIEnv *env, jobject thiz, jlong state_ptr) {
    (void) env;
    (void) thiz;
    if (state_ptr == 0) return;
    interrupt_state *state = (interrupt_state *) (intptr_t) state_ptr;
    atomic_store_explicit(&state->interrupted, 1, memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_me_rerere_common_quickjs_QuickJSInterrupt_nativeUninstall(
        JNIEnv *env, jobject thiz, jlong runtime_ptr, jlong state_ptr) {
    (void) env;
    (void) thiz;
    if (runtime_ptr != 0) {
        js_set_interrupt_handler setter = resolve_setter();
        if (setter != NULL) {
            setter((void *) (intptr_t) runtime_ptr, NULL, NULL);
        }
    }
    if (state_ptr != 0) {
        free((void *) (intptr_t) state_ptr);
    }
}
