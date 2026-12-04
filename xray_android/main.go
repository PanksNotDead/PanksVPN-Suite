// PanksVPN: Xray-core внутри Android-приложения (VLESS).
//
// Собирается как общая библиотека libxray.so (-buildmode=c-shared) и
// вызывается из Kotlin напрямую через JNI (класс com.wdtt.plus.panks.XrayNative).
// Работает в отдельном процессе :vless, чтобы не делить процесс с WireGuard.
// TUN-интерфейс создаёт VpnService, его дескриптор передаётся сюда; Xray
// читает его из переменной окружения xray.tun.fd (proxy/tun, tun_android.go).
package main

/*
#include <jni.h>
#include <stdlib.h>
#include <string.h>

static jsize panks_array_len(JNIEnv* env, jbyteArray a) { return (*env)->GetArrayLength(env, a); }
static void panks_array_copy(JNIEnv* env, jbyteArray a, jsize n, void* dst) {
	(*env)->GetByteArrayRegion(env, a, 0, n, (jbyte*)dst);
}
static jstring panks_new_string(JNIEnv* env, const char* s) { return (*env)->NewStringUTF(env, s); }
*/
import "C"

import (
	"os"
	"strconv"
	"sync"
	"unsafe"

	"github.com/xtls/xray-core/core"
	_ "github.com/xtls/xray-core/main/distro/all"
)

var (
	mu       sync.Mutex
	instance *core.Instance
)

func jbytes(env *C.JNIEnv, a C.jbyteArray) []byte {
	if a == nil {
		return nil
	}
	n := C.panks_array_len(env, a)
	if n <= 0 {
		return nil
	}
	buf := C.malloc(C.size_t(n))
	defer C.free(buf)
	C.panks_array_copy(env, a, n, buf)
	return C.GoBytes(buf, C.int(n))
}

func jstring(env *C.JNIEnv, s string) C.jstring {
	cs := C.CString(s)
	defer C.free(unsafe.Pointer(cs))
	return C.panks_new_string(env, cs)
}

func stopLocked() error {
	if instance == nil {
		return nil
	}
	err := instance.Close()
	instance = nil
	return err
}

// start(config, tunFd, assetDir): пустая строка — успех, иначе текст ошибки.
func start(config []byte, fd int, assetDir string) string {
	mu.Lock()
	defer mu.Unlock()
	_ = stopLocked()
	if fd > 0 {
		_ = os.Setenv("xray.tun.fd", strconv.Itoa(fd))
	}
	if assetDir != "" {
		_ = os.Setenv("xray.location.asset", assetDir)
	}
	inst, err := core.StartInstance("json", config)
	if err != nil {
		return err.Error()
	}
	instance = inst
	return ""
}

//export Java_com_wdtt_plus_panks_XrayNative_start
func Java_com_wdtt_plus_panks_XrayNative_start(env *C.JNIEnv, _ C.jobject, config C.jbyteArray, fd C.jint, assetDir C.jbyteArray) C.jstring {
	return jstring(env, start(jbytes(env, config), int(fd), string(jbytes(env, assetDir))))
}

//export Java_com_wdtt_plus_panks_XrayNative_stop
func Java_com_wdtt_plus_panks_XrayNative_stop(env *C.JNIEnv, _ C.jobject) C.jstring {
	mu.Lock()
	defer mu.Unlock()
	if err := stopLocked(); err != nil {
		return jstring(env, err.Error())
	}
	return jstring(env, "")
}

//export Java_com_wdtt_plus_panks_XrayNative_version
func Java_com_wdtt_plus_panks_XrayNative_version(env *C.JNIEnv, _ C.jobject) C.jstring {
	return jstring(env, core.Version())
}

func main() {}
