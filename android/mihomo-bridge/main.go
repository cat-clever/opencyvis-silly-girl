package main

/*
#include <stdint.h>
#include <stdlib.h>
typedef int (*protect_fn)(int fd);
static int call_protect(protect_fn fn, int fd) { return fn(fd); }
*/
import "C"

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
	"unsafe"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/common/observable"
	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/listener"
	LC "github.com/metacubex/mihomo/listener/config"
	mihomolog "github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

var (
	coreMu          sync.Mutex
	globalProtectFn C.protect_fn
	currentTunFd    int = -1
	currentHomeDir  string
	coreRunning     bool

	debugLogEnabled atomic.Bool
	logSubMu        sync.Mutex
	logSub          observable.Subscription[mihomolog.Event]
)

func ensureLogSubscriberLocked() {
	if logSub != nil {
		return
	}
	sub := mihomolog.Subscribe()
	logSub = sub
	go func(ch observable.Subscription[mihomolog.Event]) {
		for ev := range ch {
			if !debugLogEnabled.Load() && ev.LogLevel < mihomolog.ERROR {
				continue
			}
			coreMu.Lock()
			dir := currentHomeDir
			coreMu.Unlock()
			if dir == "" {
				continue
			}
			logPath := filepath.Join(dir, "proxy_debug.log")
			if fi, err := os.Stat(logPath); err == nil && fi.Size() > 256*1024 {
				if data, rerr := os.ReadFile(logPath); rerr == nil && len(data) > 160*1024 {
					_ = os.WriteFile(logPath, data[len(data)-160*1024:], 0o600)
				}
			}
			f, err := os.OpenFile(logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600)
			if err != nil {
				continue
			}
			ts := time.Now().Format("15:04:05.000")
			_, _ = fmt.Fprintf(f, "[%s][mihomo/%s] %s\n", ts, ev.LogLevel.String(), ev.Payload)
			_ = f.Close()
		}
	}(sub)
}

//export SetDebugLogEnabled
func SetDebugLogEnabled(enabled C.int) {
	on := enabled != 0
	debugLogEnabled.Store(on)
	if on {
		mihomolog.SetLevel(mihomolog.DEBUG)
	} else {
		mihomolog.SetLevel(mihomolog.INFO)
	}
}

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
		if int(tunFd) >= 0 {
			_ = syscall.Close(int(tunFd))
		}
		return C.CString(fmt.Sprintf("mkdir homeDir failed: %v", err))
	}
	currentHomeDir = dir
	logSubMu.Lock()
	ensureLogSubscriberLocked()
	logSubMu.Unlock()
	constant.SetHomeDir(dir)

	cfg, err := executor.ParseWithBytes([]byte(yamlStr))
	if err != nil {
		if int(tunFd) >= 0 {
			_ = syscall.Close(int(tunFd))
		}
		return C.CString(fmt.Sprintf("parse config failed: %v", err))
	}

	currentTunFd = int(tunFd)
	if cfg.General != nil {
		cfg.General.Tun.Enable = true
		cfg.General.Tun.Stack = constant.TunGvisor
		cfg.General.Tun.MTU = 9000
		cfg.General.Tun.FileDescriptor = currentTunFd
		cfg.General.Tun.AutoRoute = false
		cfg.General.Tun.AutoRedirect = false
		cfg.General.Tun.AutoDetectInterface = false
	}

	executor.ApplyConfig(cfg, true)
	if debugLogEnabled.Load() {
		mihomolog.SetLevel(mihomolog.DEBUG)
	}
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
		// Preserve the exact active TUN config so ReCreateTun sees tunConf.Equal(LastTunConf)
		// and reuses the live Android VpnService fd without closing/reopening it.
		activeTun := listener.GetTunConf()
		if activeTun.Enable && activeTun.FileDescriptor >= 0 {
			cfg.General.Tun = activeTun
		} else {
			cfg.General.Tun.Enable = true
			cfg.General.Tun.Stack = constant.TunGvisor
			cfg.General.Tun.MTU = 9000
			cfg.General.Tun.FileDescriptor = currentTunFd
			cfg.General.Tun.AutoRoute = false
			cfg.General.Tun.AutoRedirect = false
			cfg.General.Tun.AutoDetectInterface = false
		}
	}

	executor.ApplyConfig(cfg, false)
	if debugLogEnabled.Load() {
		mihomolog.SetLevel(mihomolog.DEBUG)
	}
	return nil
}

//export StopCore
func StopCore() {
	coreMu.Lock()
	defer coreMu.Unlock()

	if !coreRunning {
		return
	}
	tunWasEnabled := listener.GetTunConf().Enable
	// Reset LastTunConf to disabled and close the active TUN listener so a subsequent
	// StartCore that reuses the same fd number is never skipped by ReCreateTun.
	listener.ReCreateTun(LC.Tun{Enable: false}, tunnel.Tunnel)
	executor.Shutdown()
	if !tunWasEnabled && currentTunFd >= 0 {
		_ = syscall.Close(currentTunFd)
	}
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
	// Close stale non-OpenVPN connections so browsers pick up the newly selected node immediately.
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		info := c.Info()
		if info != nil {
			for _, chain := range info.Chain {
				if chain == "ACTIVE_OPENVPN" {
					return true
				}
			}
		}
		_ = c.Close()
		return true
	})
	return nil
}

//export TestProxyDelay
func TestProxyDelay(proxyName *C.char, testUrl *C.char, timeoutMs C.int) *C.char {
	pName := C.GoString(proxyName)
	u := C.GoString(testUrl)
	if u == "" {
		u = "https://www.gstatic.com/generate_204"
	}
	timeout := time.Duration(timeoutMs) * time.Millisecond
	if timeout <= 0 {
		timeout = 5 * time.Second
	}

	proxies := tunnel.Proxies()
	proxy, ok := proxies[pName]
	if !ok {
		return C.CString(`{"delay":-1,"error":"proxy not found"}`)
	}

	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()

	delay, err := proxy.URLTest(ctx, u, nil)
	if err != nil {
		payload, _ := json.Marshal(map[string]any{
			"name":  pName,
			"delay": -1,
			"error": err.Error(),
		})
		return C.CString(string(payload))
	}
	payload, _ := json.Marshal(map[string]any{
		"name":  pName,
		"delay": int(delay),
	})
	return C.CString(string(payload))
}

//export TestGroupDelays
func TestGroupDelays(groupName *C.char, testUrl *C.char, timeoutMs C.int) *C.char {
	gName := C.GoString(groupName)
	u := C.GoString(testUrl)
	if u == "" {
		u = "https://www.gstatic.com/generate_204"
	}
	timeout := time.Duration(timeoutMs) * time.Millisecond
	if timeout <= 0 {
		timeout = 5 * time.Second
	}

	proxies := tunnel.Proxies()
	groupProxy, ok := proxies[gName]
	if !ok {
		return C.CString("{}")
	}
	sel, ok := groupProxy.Adapter().(*outboundgroup.Selector)
	if !ok {
		return C.CString("{}")
	}

	members := sel.GetProxies(false)
	results := make(map[string]int, len(members))
	var mu sync.Mutex
	var wg sync.WaitGroup
	sem := make(chan struct{}, 8)

	for _, member := range members {
		m := member
		name := m.Name()
		if name == "DIRECT" || name == "REJECT" || name == "PASS" {
			continue
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()

			ctx, cancel := context.WithTimeout(context.Background(), timeout)
			defer cancel()
			delay, err := m.URLTest(ctx, u, nil)
			mu.Lock()
			if err != nil {
				results[name] = -1
			} else {
				results[name] = int(delay)
			}
			mu.Unlock()
		}()
	}
	wg.Wait()

	bytes, err := json.Marshal(results)
	if err != nil {
		return C.CString("{}")
	}
	return C.CString(string(bytes))
}

//export FreeCString
func FreeCString(ptr *C.char) {
	if ptr != nil {
		C.free(unsafe.Pointer(ptr))
	}
}

func main() {}
