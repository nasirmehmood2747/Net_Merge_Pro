package netmergeengine

import (
	"encoding/json"
	"errors"
	"fmt"
	"sync"
)

// Sentinel errors returned by the native engine API.
var (
	ErrInvalidTunFd         = errors.New("invalid TUN file descriptor: must be >= 0")
	ErrInvalidMtu           = errors.New("invalid MTU: must be between 576 and 9000")
	ErrNilHostCallback      = errors.New("HostCallback must not be nil")
	ErrAlreadyRunning       = errors.New("netmergeengine is already running")
	ErrForwardingNotEnabled = errors.New("Phase A1.4 foundation only: real gVisor packet forwarding is not enabled yet")
)

// PacketStack abstracts the underlying user-space TCP/IP stack (gVisor in Phase B).
// This is a Go-only testing/abstraction seam ignored by gomobile/gobind.
type PacketStack interface {
	Start() error
	Stop() error
	CloseNetworkSessions(networkId string) int
	CloseSessionById(sessionId string) bool
	IsForwardingImplemented() bool
}

// PacketStackFactory constructs a PacketStack for a validated Start() invocation.
// This is a Go-only testing/abstraction seam ignored by gomobile/gobind.
type PacketStackFactory func(
	config EngineConfig,
	callback HostCallback,
	metrics *MetricsCollector,
	sessions *SessionRegistry,
	policy *PolicyStore,
) (PacketStack, error)

// Engine manages a single native forwarding session behind a thread-safe lifecycle lock.
type Engine struct {
	mu         sync.Mutex
	stack      PacketStack
	callback   HostCallback
	generation uint64
	starting   bool
	running    bool
	metrics    *MetricsCollector
	sessions   *SessionRegistry
	policy     *PolicyStore
	factory    PacketStackFactory
}

// NewEngine creates an isolated Engine instance with the given stack factory.
// Passing nil uses the honest Phase A1 stub factory returning ErrForwardingNotEnabled.
func NewEngine(factory PacketStackFactory) *Engine {
	if factory == nil {
		factory = phaseA1UnimplementedFactory
	}
	return &Engine{
		metrics:  &MetricsCollector{},
		sessions: newSessionRegistry(),
		policy:   newPolicyStore(),
		factory:  factory,
	}
}

func phaseA1UnimplementedFactory(
	_ EngineConfig,
	_ HostCallback,
	_ *MetricsCollector,
	_ *SessionRegistry,
	_ *PolicyStore,
) (PacketStack, error) {
	return nil, ErrForwardingNotEnabled
}

// Start validates config and callback and starts the configured PacketStack.
//
// File Descriptor Ownership Contract (Phase B):
//   - Kotlin owns the original ParcelFileDescriptor returned by VpnService.Builder.establish().
//   - The future gVisor implementation MUST call syscall.Dup(config.TunFd) during stack creation
//     so Go owns its own independent duplicate FD and Kotlin can safely close its
//     ParcelFileDescriptor without double-closing Go's descriptor.
//   - In Phase A1, Start() returns ErrForwardingNotEnabled and does NOT read, write, or close TunFd.
func (e *Engine) Start(config *EngineConfig, callback HostCallback) (err error) {
	acquiredStart := false
	var startGen uint64
	var activeStack PacketStack
	defer func() {
		if r := recover(); r != nil {
			if activeStack != nil {
				safeStopStack(activeStack, e.metrics, callback)
			}
			if acquiredStart {
				e.mu.Lock()
				if e.generation == startGen && !e.running {
					e.starting = false
					e.callback = nil
				}
				e.mu.Unlock()
			}
			msg := fmt.Sprintf("native Start panic recovered: %v", r)
			e.metrics.RecordEngineError(msg)
			safeLog(callback, "E", msg)
			err = errors.New(msg)
		}
	}()

	if valErr := config.Validate(); valErr != nil {
		e.metrics.RecordEngineError(valErr.Error())
		return valErr
	}
	if callback == nil {
		e.metrics.RecordEngineError(ErrNilHostCallback.Error())
		return ErrNilHostCallback
	}
	cfgCopy := *config

	e.mu.Lock()
	if e.running || e.starting {
		e.mu.Unlock()
		return ErrAlreadyRunning
	}
	e.generation++
	startGen = e.generation
	e.starting = true
	acquiredStart = true
	e.metrics.Reset(false)
	e.callback = callback
	factory := e.factory
	e.mu.Unlock()

	clearStarting := func() {
		e.mu.Lock()
		if e.generation == startGen && !e.running {
			e.starting = false
			e.callback = nil
		}
		e.mu.Unlock()
	}

	stack, buildErr := factory(cfgCopy, callback, e.metrics, e.sessions, e.policy)
	if buildErr != nil {
		clearStarting()
		e.metrics.RecordEngineError(buildErr.Error())
		safeLog(callback, "W", "Engine Start aborted: "+buildErr.Error())
		return buildErr
	}
	if stack == nil {
		clearStarting()
		nilErr := errors.New("PacketStack factory returned nil stack without error")
		e.metrics.RecordEngineError(nilErr.Error())
		safeLog(callback, "E", nilErr.Error())
		return nilErr
	}
	activeStack = stack

	// Check if Stop() raced while factory() was running before starting the stack.
	e.mu.Lock()
	cancelledBeforeStart := !e.starting || e.generation != startGen
	e.mu.Unlock()
	if cancelledBeforeStart {
		safeStopStack(stack, e.metrics, callback)
		activeStack = nil
		clearStarting()
		return errors.New("engine Start cancelled by concurrent Stop")
	}

	if startErr := stack.Start(); startErr != nil {
		safeStopStack(stack, e.metrics, callback)
		activeStack = nil
		clearStarting()
		e.metrics.RecordEngineError(startErr.Error())
		safeLog(callback, "E", "PacketStack Start failed: "+startErr.Error())
		return startErr
	}

	e.mu.Lock()
	if e.running || !e.starting || e.generation != startGen {
		cancelled := e.generation != startGen
		if !cancelled {
			e.starting = false
			e.callback = nil
		}
		e.mu.Unlock()
		safeStopStack(stack, e.metrics, callback)
		activeStack = nil
		if cancelled {
			return errors.New("engine Start cancelled by concurrent Stop")
		}
		return ErrAlreadyRunning
	}
	e.stack = stack
	activeStack = nil
	e.starting = false
	e.running = true
	e.metrics.forwardingEnabled.Store(stack.IsForwardingImplemented())
	e.metrics.SetRunning(true)
	e.mu.Unlock()

	safeLog(callback, "I", fmt.Sprintf(
		"Engine started | mtu=%d ipv4=%v ipv6=%v mode=%s forwarding=%v",
		cfgCopy.Mtu, cfgCopy.EnableIpv4, cfgCopy.EnableIpv6, cfgCopy.NetworkSelectionMode, stack.IsForwardingImplemented(),
	))
	return nil
}

// Stop tears down the active PacketStack, cancels any in-flight Start, and closes all tracked sessions.
// Safe to call repeatedly and from any goroutine/thread.
func (e *Engine) Stop() {
	e.mu.Lock()
	e.generation++
	stack := e.stack
	callback := e.callback
	wasRunning := e.running
	wasStarting := e.starting
	e.stack = nil
	e.callback = nil
	e.starting = false
	e.running = false
	e.mu.Unlock()

	if !wasRunning && !wasStarting && stack == nil {
		e.metrics.SetRunning(false)
		return
	}

	defer func() {
		if r := recover(); r != nil {
			msg := fmt.Sprintf("native Stop panic recovered: %v", r)
			e.metrics.RecordEngineError(msg)
			safeLog(callback, "E", msg)
		}
		e.metrics.SetRunning(false)
		e.metrics.SetActiveCounts(0, 0)
	}()

	if stack != nil {
		safeStopStack(stack, e.metrics, callback)
	}
	e.sessions.CloseAll()
	safeLog(callback, "I", "Engine stopped cleanly")
}

// IsRunning reports whether a live PacketStack is currently started.
func (e *Engine) IsRunning() bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.running
}

// SetNetworks validates and stores candidate non-VPN Android network descriptors as JSON.
// In Phase A1, this stores configuration only and does not initiate outbound sockets or forwarding.
func (e *Engine) SetNetworks(networksJson string) error {
	if err := e.policy.SetNetworks(networksJson); err != nil {
		e.metrics.RecordEngineError(err.Error())
		return err
	}
	return nil
}

// SetNetworkPolicy validates and stores connection-level scheduling policy as JSON.
// Rejects pinFlowsToNetwork=false because single-flow bonding requires a remote relay.
func (e *Engine) SetNetworkPolicy(policyJson string) error {
	if err := e.policy.SetPolicy(policyJson); err != nil {
		e.metrics.RecordEngineError(err.Error())
		return err
	}
	return nil
}

// GetConfiguredNetworks returns currently stored network descriptors as a JSON array.
func (e *Engine) GetConfiguredNetworks() string {
	return e.policy.NetworksJSON()
}

// GetNetworkPolicy returns the currently stored scheduling policy as JSON.
func (e *Engine) GetNetworkPolicy() string {
	return e.policy.PolicyJSON()
}

// CloseNetworkSessions terminates all active flows pinned to networkId.
func (e *Engine) CloseNetworkSessions(networkId string) (closed int) {
	e.mu.Lock()
	stack := e.stack
	callback := e.callback
	e.mu.Unlock()

	defer func() {
		if r := recover(); r != nil {
			msg := fmt.Sprintf("native CloseNetworkSessions panic recovered: %v", r)
			e.metrics.RecordEngineError(msg)
			safeLog(callback, "E", msg)
		}
		tcpCount, udpCount := e.sessions.counts()
		e.metrics.SetActiveCounts(tcpCount, udpCount)
	}()

	closed = e.sessions.CloseByNetwork(networkId)
	if stack != nil {
		closed += stack.CloseNetworkSessions(networkId)
	}
	return closed
}

// CloseSessionById terminates a single tracked TCP or UDP session.
func (e *Engine) CloseSessionById(sessionId string) (closed bool) {
	e.mu.Lock()
	stack := e.stack
	callback := e.callback
	e.mu.Unlock()

	defer func() {
		if r := recover(); r != nil {
			msg := fmt.Sprintf("native CloseSessionById panic recovered: %v", r)
			e.metrics.RecordEngineError(msg)
			safeLog(callback, "E", msg)
		}
		tcpCount, udpCount := e.sessions.counts()
		e.metrics.SetActiveCounts(tcpCount, udpCount)
	}()

	closed = e.sessions.CloseById(sessionId)
	if stack != nil && stack.CloseSessionById(sessionId) {
		closed = true
	}
	return closed
}

// GetMetrics returns real zero-based engine counters serialized as JSON.
func (e *Engine) GetMetrics() string {
	tcpCount, udpCount := e.sessions.counts()
	e.metrics.SetActiveCounts(tcpCount, udpCount)
	return e.metrics.SnapshotJSON()
}

// GetActiveConnections returns currently tracked sessions serialized as a JSON array.
func (e *Engine) GetActiveConnections() string {
	return e.sessions.SnapshotJSON()
}

func safeStopStack(stack PacketStack, metrics *MetricsCollector, cb HostCallback) {
	if stack == nil {
		return
	}
	defer func() {
		if r := recover(); r != nil {
			msg := fmt.Sprintf("PacketStack Stop panic recovered: %v", r)
			if metrics != nil {
				metrics.RecordEngineError(msg)
			}
			safeLog(cb, "E", msg)
		}
	}()
	if err := stack.Stop(); err != nil {
		if metrics != nil {
			metrics.RecordEngineError("PacketStack Stop error: " + err.Error())
		}
		safeLog(cb, "W", "PacketStack Stop error: "+err.Error())
	}
}

func safeLog(cb HostCallback, level string, message string) {
	if cb == nil {
		return
	}
	defer func() {
		_ = recover()
	}()
	cb.OnLog(level, message)
}

// --- Package-level gomobile-exported singleton API ---

var defaultEngine = NewEngine(nil)

// Start validates config and attempts to start the singleton engine.
// In Phase A1, this always returns ErrForwardingNotEnabled after input validation.
func Start(config *EngineConfig, callback HostCallback) error {
	return defaultEngine.Start(config, callback)
}

// Stop shuts down the singleton engine cleanly and is safe to call repeatedly.
func Stop() {
	defaultEngine.Stop()
}

// IsRunning returns true only if a live PacketStack is active.
func IsRunning() bool {
	return defaultEngine.IsRunning()
}

// SetNetworks validates and stores the current non-VPN physical networks list (JSON).
func SetNetworks(networksJson string) error {
	return defaultEngine.SetNetworks(networksJson)
}

// SetNetworkPolicy validates and stores connection-level scheduling policy (JSON).
func SetNetworkPolicy(policyJson string) error {
	return defaultEngine.SetNetworkPolicy(policyJson)
}

// GetConfiguredNetworks returns stored network descriptors as JSON.
func GetConfiguredNetworks() string {
	return defaultEngine.GetConfiguredNetworks()
}

// GetNetworkPolicy returns stored scheduling policy as JSON.
func GetNetworkPolicy() string {
	return defaultEngine.GetNetworkPolicy()
}

// CloseNetworkSessions closes all active flows bound to networkId.
func CloseNetworkSessions(networkId string) int {
	return defaultEngine.CloseNetworkSessions(networkId)
}

// CloseSessionById closes a single active flow by sessionId.
func CloseSessionById(sessionId string) bool {
	return defaultEngine.CloseSessionById(sessionId)
}

// GetMetrics returns JSON matching MetricsSnapshot.
func GetMetrics() string {
	return defaultEngine.GetMetrics()
}

// GetActiveConnections returns JSON array matching []ActiveConnectionInfo.
func GetActiveConnections() string {
	return defaultEngine.GetActiveConnections()
}

// GetEngineInfo returns static module capability metadata as JSON.
func GetEngineInfo() string {
	info := EngineInfo{
		Version:               PhaseVersion,
		Phase:                 "Phase A1.4 (Foundation Only — API Contract 1.0.0 Frozen)",
		StackBackend:          "gvisor-netstack-planned",
		ForwardingImplemented: false,
		SupportsIpv6:          false,
		DefaultMtu:            DefaultMTU,
		Requires16KbAlignment: true,
		ApplicationIdTarget:   "com.nextgenfix.netmergepro",
	}
	data, err := json.Marshal(info)
	if err != nil {
		return "{}"
	}
	return string(data)
}
