package main

/*
#include <stdint.h>
#include <stdlib.h>
typedef int (*protect_fn)(int fd);
static int call_protect(protect_fn fn, int fd) { return fn(fd); }
*/
import "C"

import (
	"encoding/json"
	"fmt"
	"os"
	"sync"
	"syscall"
	"unsafe"

	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

var (
	coreMu          sync.Mutex
	globalProtectFn C.protect_fn
	currentTunFd    int = -1
	coreRunning     bool
)

//export RegisterProtectCallback
func RegisterProtectCallback(fn C.protect_fn) {
	coreMu.Lock()
	globalProtectFn = fn
	coreMu.Unlock()

	dialer.DefaultSocketHook = func(network, address string, conn syscall.RawConn) error {
		return conn.Control(func(fd uintptr) {
			coreMu.Lock()
			cb := globalProtectFn
			coreMu.Unlock()
			if cb != nil {
				C.call_protect(cb, C.int(fd))
			}
		})
	}
}

//export StartCore
func StartCore(homeDir *C.char, configYaml *C.char, tunFd C.int) *C.char {
	coreMu.Lock()
	defer coreMu.Unlock()

	dir := C.GoString(homeDir)
	yamlStr := C.GoString(configYaml)

	if err := os.MkdirAll(dir, 0o700); err != nil {
		return C.CString(fmt.Sprintf("mkdir homeDir failed: %v", err))
	}
	constant.SetHomeDir(dir)

	cfg, err := executor.ParseWithBytes([]byte(yamlStr))
	if err != nil {
		return C.CString(fmt.Sprintf("parse config failed: %v", err))
	}

	currentTunFd = int(tunFd)
	if cfg.General != nil {
		cfg.General.Tun.Enable = true
		cfg.General.Tun.FileDescriptor = currentTunFd
		cfg.General.Tun.AutoRoute = false
		cfg.General.Tun.AutoDetectInterface = false
	}

	executor.ApplyConfig(cfg, true)
	coreRunning = true
	return nil
}

//export ReloadConfig
func ReloadConfig(configYaml *C.char) *C.char {
	coreMu.Lock()
	defer coreMu.Unlock()

	if !coreRunning {
		return C.CString("core is not running")
	}

	yamlStr := C.GoString(configYaml)
	cfg, err := executor.ParseWithBytes([]byte(yamlStr))
	if err != nil {
		return C.CString(fmt.Sprintf("parse reload config failed: %v", err))
	}

	if cfg.General != nil && currentTunFd >= 0 {
		cfg.General.Tun.Enable = true
		cfg.General.Tun.FileDescriptor = currentTunFd
		cfg.General.Tun.AutoRoute = false
		cfg.General.Tun.AutoDetectInterface = false
	}

	executor.ApplyConfig(cfg, false)
	return nil
}

//export StopCore
func StopCore() {
	coreMu.Lock()
	defer coreMu.Unlock()

	if !coreRunning {
		return
	}
	executor.Shutdown()
	statistic.DefaultManager.ResetStatistic()
	currentTunFd = -1
	coreRunning = false
}

//export NotifyNetworkChanged
func NotifyNetworkChanged() {
	coreMu.Lock()
	running := coreRunning
	coreMu.Unlock()
	if !running {
		return
	}
	// Close existing connections so OpenVPN / proxy UDP & TCP sessions rebuild cleanly on the new network.
	for _, conn := range statistic.DefaultManager.Snapshot().Connections {
		_ = conn.Close()
	}
}

//export GetTrafficStats
func GetTrafficStats() *C.char {
	upSpeed, downSpeed := statistic.DefaultManager.Now()
	snapshot := statistic.DefaultManager.Snapshot()
	payload := map[string]int64{
		"upSpeed":   upSpeed,
		"downSpeed": downSpeed,
		"upTotal":   snapshot.UploadTotal,
		"downTotal": snapshot.DownloadTotal,
	}
	bytes, err := json.Marshal(payload)
	if err != nil {
		return C.CString("{}")
	}
	return C.CString(string(bytes))
}

//export GetCoreVersion
func GetCoreVersion() *C.char {
	return C.CString(constant.Version)
}

//export FreeCString
func FreeCString(ptr *C.char) {
	if ptr != nil {
		C.free(unsafe.Pointer(ptr))
	}
}

func main() {}
