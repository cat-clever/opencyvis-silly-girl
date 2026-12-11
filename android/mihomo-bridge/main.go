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
	"sort"
	"sync"
	"syscall"
	"unsafe"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/tunnel"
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
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		_ = c.Close()
		return true
	})
}

//export GetTrafficStats
func GetTrafficStats() *C.char {
	upSpeed, downSpeed := statistic.DefaultManager.Now()
	upTotal, downTotal := statistic.DefaultManager.Total()
	payload := map[string]int64{
		"upSpeed":   upSpeed,
		"downSpeed": downSpeed,
		"upTotal":   upTotal,
		"downTotal": downTotal,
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

type proxyGroupInfo struct {
	Name string   `json:"name"`
	Type string   `json:"type"`
	Now  string   `json:"now"`
	All  []string `json:"all"`
}

//export GetProxyGroups
func GetProxyGroups() *C.char {
	proxies := tunnel.Proxies()
	groups := make([]proxyGroupInfo, 0)
	for name, proxy := range proxies {
		if name == "GLOBAL" {
			continue
		}
		if sel, ok := proxy.Adapter().(*outboundgroup.Selector); ok {
			allProxies := sel.GetProxies(false)
			allNames := make([]string, 0, len(allProxies))
			for _, p := range allProxies {
				allNames = append(allNames, p.Name())
			}
			groups = append(groups, proxyGroupInfo{
				Name: name,
				Type: "Selector",
				Now:  sel.Now(),
				All:  allNames,
			})
		}
	}
	sort.Slice(groups, func(i, j int) bool {
		return groups[i].Name < groups[j].Name
	})
	bytes, err := json.Marshal(groups)
	if err != nil {
		return C.CString("[]")
	}
	return C.CString(string(bytes))
}

//export SelectProxyGroup
func SelectProxyGroup(groupName *C.char, proxyName *C.char) *C.char {
	gName := C.GoString(groupName)
	pName := C.GoString(proxyName)

	proxies := tunnel.Proxies()
	proxy, ok := proxies[gName]
	if !ok {
		return C.CString(fmt.Sprintf("proxy group not found: %s", gName))
	}
	sel, ok := proxy.Adapter().(*outboundgroup.Selector)
	if !ok {
		return C.CString(fmt.Sprintf("proxy group is not selectable: %s", gName))
	}
	if err := sel.Set(pName); err != nil {
		return C.CString(err.Error())
	}
	return nil
}

//export FreeCString
func FreeCString(ptr *C.char) {
	if ptr != nil {
		C.free(unsafe.Pointer(ptr))
	}
}

func main() {}
