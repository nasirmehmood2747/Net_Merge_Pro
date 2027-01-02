package netmergeengine

import (
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
)

type fakeCallback struct {
	mu   sync.Mutex
	logs []string
}

func (f *fakeCallback) AllocateFlow(bool, bool, string, int, string, int) (*FlowDecision, error) {
	return &FlowDecision{Allow: false, Reason: "phase-a1-test"}, nil
}

func (f *fakeCallback) ReallocateExcluding(bool, bool, string, int, string) (*FlowDecision, error) {
	return &FlowDecision{Allow: false, Reason: "phase-a1-test"}, nil
}

func (f *fakeCallback) ProtectAndBind(int, string, bool) int {
	return ErrCodeNoNetwork
}

func (f *fakeCallback) OnFlowEstablished(string, string) {}

func (f *fakeCallback) OnFlowClosed(string, string, string, string, int64, int64) {}

func (f *fakeCallback) OnFlowFailed(string, string, string) {}

func (f *fakeCallback) OnDnsEvent(string, string) {}

func (f *fakeCallback) OnLog(level string, message string) {
	f.mu.Lock()
	f.logs = append(f.logs, level+":"+message)
	f.mu.Unlock()
}

type fakeStack struct {
	startErr        error
	stopErr         error
	panicOnStart    bool
	panicOnStop     bool
	forwardingLive  bool
	stoppedCount    atomic.Int32
	closedNetCalls  atomic.Int32
	closedSessCalls atomic.Int32
}

func (s *fakeStack) Start() error {
	if s.panicOnStart {
		panic("boom-start")
	}
	return s.startErr
}

func (s *fakeStack) Stop() error {
	s.stoppedCount.Add(1)
	if s.panicOnStop {
		panic("boom-stop")
	}
	return s.stopErr
}

func (s *fakeStack) CloseNetworkSessions(string) int {
	return int(s.closedNetCalls.Add(1))
}

func (s *fakeStack) CloseSessionById(string) bool {
	s.closedSessCalls.Add(1)
	return true
}

func (s *fakeStack) IsForwardingImplemented() bool {
	return s.forwardingLive
}

func TestStartValidation(t *testing.T) {
	cb := &fakeCallback{}
	eng := NewEngine(nil)

	if err := eng.Start(nil, cb); !errors.Is(err, ErrNilConfig) {
		t.Fatalf("expected ErrNilConfig, got %v", err)
	}
	badFd := DefaultEngineConfig(-1)
	if err := eng.Start(badFd, cb); !errors.Is(err, ErrInvalidTunFd) {
		t.Fatalf("expected ErrInvalidTunFd, got %v", err)
	}
	tooSmall := DefaultEngineConfig(42)
	tooSmall.Mtu = MinMTU - 1
	if err := eng.Start(tooSmall, cb); !errors.Is(err, ErrInvalidMtu) {
		t.Fatalf("expected ErrInvalidMtu for too small MTU, got %v", err)
	}
	tooLarge := DefaultEngineConfig(42)
	tooLarge.Mtu = MaxMTU + 1
	if err := eng.Start(tooLarge, cb); !errors.Is(err, ErrInvalidMtu) {
		t.Fatalf("expected ErrInvalidMtu for too large MTU, got %v", err)
	}
	noIp := DefaultEngineConfig(42)
	noIp.EnableIpv4 = false
	noIp.EnableIpv6 = false
	if err := eng.Start(noIp, cb); !errors.Is(err, ErrNoIpFamilyEnabled) {
		t.Fatalf("expected ErrNoIpFamilyEnabled, got %v", err)
	}
	badMode := DefaultEngineConfig(42)
	badMode.NetworkSelectionMode = "SINGLE_FLOW_MAGIC"
	if err := eng.Start(badMode, cb); !errors.Is(err, ErrInvalidSchedMode) {
		t.Fatalf("expected ErrInvalidSchedMode, got %v", err)
	}
	badLog := DefaultEngineConfig(42)
	badLog.LogLevel = "TRACE_PAYLOADS"
	if err := eng.Start(badLog, cb); !errors.Is(err, ErrInvalidLogLevel) {
		t.Fatalf("expected ErrInvalidLogLevel, got %v", err)
	}
	if err := eng.Start(DefaultEngineConfig(42), nil); !errors.Is(err, ErrNilHostCallback) {
		t.Fatalf("expected ErrNilHostCallback, got %v", err)
	}
	if eng.IsRunning() {
		t.Fatalf("engine must not report running after validation failure")
	}
}

func TestSetNetworksAndPolicyValidation(t *testing.T) {
	eng := NewEngine(nil)

	validNetworks := `[
		{"networkId":"net-wifi","networkType":"wifi","interfaceName":"wlan0","isValidated":true,"isAvailable":true,"isVpn":false,"isDefault":true,"ipv4DnsServers":["192.168.1.1"],"weight":60,"priority":1},
		{"networkId":"net-cell","networkType":"MOBILE","interfaceName":"rmnet_data0","isValidated":true,"isAvailable":true,"isVpn":false,"isDefault":false,"ipv4DnsServers":["8.8.8.8"],"weight":40,"priority":2},
		{"networkId":"net-eth","networkType":"ETHERNET","interfaceName":"eth0","isValidated":true,"isAvailable":true,"isVpn":false,"isDefault":false,"weight":80,"priority":1}
	]`
	if err := eng.SetNetworks(validNetworks); err != nil {
		t.Fatalf("expected valid networks accepted, got %v", err)
	}

	var stored []NetworkDescriptor
	if err := json.Unmarshal([]byte(eng.GetConfiguredNetworks()), &stored); err != nil {
		t.Fatalf("failed to decode stored networks: %v", err)
	}
	if len(stored) != 3 || stored[0].NetworkType != "WIFI" {
		t.Fatalf("expected 3 normalized networks, got %+v", stored)
	}

	if err := eng.SetNetworks(`[{"networkId":"vpn0","networkType":"WIFI","isVpn":true}]`); !errors.Is(err, ErrVpnNetworkRejected) {
		t.Fatalf("expected ErrVpnNetworkRejected, got %v", err)
	}
	if err := eng.SetNetworks(`[{"networkId":"dup","networkType":"WIFI"},{"networkId":"dup","networkType":"MOBILE"}]`); !errors.Is(err, ErrInvalidNetworkJson) {
		t.Fatalf("expected duplicate networkId error, got %v", err)
	}
	if err := eng.SetNetworks(`[{"networkId":"bad","networkType":"BLUETOOTH"}]`); !errors.Is(err, ErrInvalidNetworkJson) {
		t.Fatalf("expected invalid networkType error, got %v", err)
	}
	if err := eng.SetNetworks(`null`); !errors.Is(err, ErrInvalidNetworkJson) {
		t.Fatalf("expected null network payload rejected, got %v", err)
	}
	if err := eng.SetNetworks(`[]`); err != nil {
		t.Fatalf("expected empty network list to clear cleanly, got %v", err)
	}

	validPolicy := `{"schedulingMode":"WEIGHTED","enabledTypes":["WIFI","MOBILE","ETHERNET"],"weights":{"WIFI":70,"MOBILE":30},"priorities":{"WIFI":1,"MOBILE":2},"pinFlowsToNetwork":true}`
	if err := eng.SetNetworkPolicy(validPolicy); err != nil {
		t.Fatalf("expected valid policy accepted, got %v", err)
	}
	if err := eng.SetNetworkPolicy(`{"schedulingMode":"BALANCED","enabledTypes":["WIFI"],"pinFlowsToNetwork":false}`); !errors.Is(err, ErrFlowPinningReq) {
		t.Fatalf("expected ErrFlowPinningReq when pinFlowsToNetwork=false, got %v", err)
	}
	if err := eng.SetNetworkPolicy(`{"schedulingMode":"BONDING","enabledTypes":["WIFI"],"pinFlowsToNetwork":true}`); !errors.Is(err, ErrInvalidSchedMode) {
		t.Fatalf("expected ErrInvalidSchedMode, got %v", err)
	}

	var defPolicy NetworkPolicy
	if err := json.Unmarshal([]byte(DefaultNetworkPolicyJSON()), &defPolicy); err != nil {
		t.Fatalf("invalid DefaultNetworkPolicyJSON: %v", err)
	}
	if defPolicy.SchedulingMode != "BALANCED" || !defPolicy.PinFlowsToNetwork || len(defPolicy.EnabledTypes) != 3 {
		t.Fatalf("unexpected default policy JSON: %+v", defPolicy)
	}
}

func TestDefaultPhaseA1EngineReportsHonestUnimplementedState(t *testing.T) {
	cb := &fakeCallback{}
	stubEng := NewEngine(phaseA1UnimplementedFactory)

	err := stubEng.Start(DefaultEngineConfig(10), cb)
	if !errors.Is(err, ErrForwardingNotEnabled) {
		t.Fatalf("expected ErrForwardingNotEnabled from stub factory, got %v", err)
	}
	if stubEng.IsRunning() {
		t.Fatalf("stub engine must never report running")
	}

	if !isGVisorBuild {
		defaultEng := NewEngine(nil)
		if defErr := defaultEng.Start(DefaultEngineConfig(10), cb); !errors.Is(defErr, ErrForwardingNotEnabled) {
			t.Fatalf("expected ErrForwardingNotEnabled from non-gVisor NewEngine(nil), got %v", defErr)
		}
		if defaultEng.IsRunning() {
			t.Fatalf("Phase A1 engine must never report running")
		}
	}

	var snap MetricsSnapshot
	if err := json.Unmarshal([]byte(stubEng.GetMetrics()), &snap); err != nil {
		t.Fatalf("invalid metrics JSON: %v", err)
	}
	if snap.IsRunning || snap.ForwardingImplemented {
		t.Fatalf("unexpected running/forwarding flags: %+v", snap)
	}
	if snap.TunPacketsReceived != 0 || snap.BytesReceived != 0 || snap.BytesTransmitted != 0 {
		t.Fatalf("counters must remain strictly zero without live forwarding: %+v", snap)
	}
	if snap.EngineErrors < 1 {
		t.Fatalf("expected EngineErrors >= 1 after rejected Start, got %d", snap.EngineErrors)
	}

	var info EngineInfo
	if err := json.Unmarshal([]byte(GetEngineInfo()), &info); err != nil {
		t.Fatalf("invalid engine info JSON: %v", err)
	}
	if info.ForwardingImplemented != isGVisorBuild {
		t.Fatalf("expected ForwardingImplemented=%v for isGVisorBuild=%v, got %v", isGVisorBuild, isGVisorBuild, info.ForwardingImplemented)
	}
	if info.SupportsIpv6 {
		t.Fatalf("EngineInfo must honestly report SupportsIpv6=false (IPv4-only)")
	}
	if info.ApplicationIdTarget != "com.nextgenfix.netmergepro" {
		t.Fatalf("unexpected applicationIdTarget: %s", info.ApplicationIdTarget)
	}
	if !info.Requires16KbAlignment {
		t.Fatalf("expected Requires16KbAlignment=true")
	}
}

func TestLifecycleWithInjectableStack(t *testing.T) {
	cb := &fakeCallback{}
	fs := &fakeStack{forwardingLive: true}
	var capturedSessions *SessionRegistry
	eng := NewEngine(func(_ EngineConfig, _ HostCallback, _ *MetricsCollector, sessions *SessionRegistry, _ *PolicyStore) (PacketStack, error) {
		capturedSessions = sessions
		return fs, nil
	})

	cfg := DefaultEngineConfig(12)
	if err := eng.Start(cfg, cb); err != nil {
		t.Fatalf("unexpected Start error: %v", err)
	}
	if !eng.IsRunning() {
		t.Fatalf("expected IsRunning() == true")
	}
	if err := eng.Start(cfg, cb); !errors.Is(err, ErrAlreadyRunning) {
		t.Fatalf("expected ErrAlreadyRunning on duplicate Start, got %v", err)
	}

	var closedWifi atomic.Int32
	var closedCell atomic.Int32
	capturedSessions.Register(ActiveConnectionInfo{
		SessionId:        "tcp-1",
		Protocol:         "TCP",
		NetworkId:        "net-wifi",
		DestinationIp:    "1.1.1.1",
		DestinationPort:  443,
		StartedAtEpochMs: 1000,
	}, func() { closedWifi.Add(1) })
	capturedSessions.Register(ActiveConnectionInfo{
		SessionId:        "udp-1",
		Protocol:         "DNS/UDP",
		IsDns:            true,
		NetworkId:        "net-cell",
		DestinationIp:    "8.8.8.8",
		DestinationPort:  53,
		StartedAtEpochMs: 2000,
	}, func() { closedCell.Add(1) })

	var active []ActiveConnectionInfo
	if err := json.Unmarshal([]byte(eng.GetActiveConnections()), &active); err != nil {
		t.Fatalf("invalid active connections JSON: %v", err)
	}
	if len(active) != 2 || active[0].SessionId != "udp-1" {
		t.Fatalf("expected 2 active sessions sorted newest-first, got %+v", active)
	}
	if tcp, udp := capturedSessions.TCPCount(), capturedSessions.UDPCount(); tcp != 1 || udp != 1 {
		t.Fatalf("expected TCPCount=1 UDPCount=1, got tcp=%d udp=%d", tcp, udp)
	}

	if closed := eng.CloseNetworkSessions("net-wifi"); closed < 1 {
		t.Fatalf("expected wifi session closed, got %d", closed)
	}
	if closedWifi.Load() != 1 || closedCell.Load() != 0 {
		t.Fatalf("unexpected close counts wifi=%d cell=%d", closedWifi.Load(), closedCell.Load())
	}
	if tcp, udp := capturedSessions.TCPCount(), capturedSessions.UDPCount(); tcp != 0 || udp != 1 {
		t.Fatalf("expected TCPCount=0 UDPCount=1 after wifi teardown, got tcp=%d udp=%d", tcp, udp)
	}

	if !eng.CloseSessionById("udp-1") {
		t.Fatalf("expected CloseSessionById(udp-1) == true")
	}
	if closedCell.Load() != 1 {
		t.Fatalf("expected cell session close callback once, got %d", closedCell.Load())
	}
	if tcp, udp := capturedSessions.TCPCount(), capturedSessions.UDPCount(); tcp != 0 || udp != 0 {
		t.Fatalf("expected TCPCount=0 UDPCount=0 after closing all sessions, got tcp=%d udp=%d", tcp, udp)
	}

	eng.Stop()
	eng.Stop() // idempotent second call
	if eng.IsRunning() {
		t.Fatalf("expected IsRunning() == false after Stop")
	}
	if fs.stoppedCount.Load() != 1 {
		t.Fatalf("expected PacketStack.Stop() called exactly once, got %d", fs.stoppedCount.Load())
	}
}

func TestPanicRecoveryIsolatesNativeFailures(t *testing.T) {
	cb := &fakeCallback{}
	engStartPanic := NewEngine(func(EngineConfig, HostCallback, *MetricsCollector, *SessionRegistry, *PolicyStore) (PacketStack, error) {
		return &fakeStack{panicOnStart: true}, nil
	})
	err := engStartPanic.Start(DefaultEngineConfig(15), cb)
	if err == nil || !strings.Contains(err.Error(), "boom-start") {
		t.Fatalf("expected recovered start panic error, got %v", err)
	}
	if engStartPanic.IsRunning() {
		t.Fatalf("engine must not remain running after start panic")
	}

	engStopPanic := NewEngine(func(EngineConfig, HostCallback, *MetricsCollector, *SessionRegistry, *PolicyStore) (PacketStack, error) {
		return &fakeStack{panicOnStop: true}, nil
	})
	if err := engStopPanic.Start(DefaultEngineConfig(16), cb); err != nil {
		t.Fatalf("unexpected start error: %v", err)
	}
	engStopPanic.Stop() // must not panic
	if engStopPanic.IsRunning() {
		t.Fatalf("engine must report stopped after recovered stop panic")
	}
}

func TestConcurrentLifecyclePolicyAndSnapshotAccess(t *testing.T) {
	cb := &fakeCallback{}
	eng := NewEngine(func(EngineConfig, HostCallback, *MetricsCollector, *SessionRegistry, *PolicyStore) (PacketStack, error) {
		return &fakeStack{forwardingLive: true}, nil
	})
	if err := eng.Start(DefaultEngineConfig(20), cb); err != nil {
		t.Fatalf("Start failed: %v", err)
	}

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for j := 0; j < 50; j++ {
				_ = eng.IsRunning()
				_ = eng.GetMetrics()
				_ = eng.GetActiveConnections()
				_ = eng.GetConfiguredNetworks()
				_ = eng.GetNetworkPolicy()
				if id%2 == 0 {
					_ = eng.SetNetworks(`[{"networkId":"net-wifi","networkType":"WIFI","isValidated":true,"isAvailable":true,"isVpn":false}]`)
				} else {
					_ = eng.SetNetworkPolicy(`{"schedulingMode":"BALANCED","enabledTypes":["WIFI","MOBILE"],"pinFlowsToNetwork":true}`)
				}
			}
		}(i)
	}
	wg.Wait()
	eng.Stop()
}

func TestStartFailureClearsCallbackAndConcurrentStartRejected(t *testing.T) {
	cb := &fakeCallback{}
	entered := make(chan struct{})
	release := make(chan struct{})

	eng := NewEngine(func(EngineConfig, HostCallback, *MetricsCollector, *SessionRegistry, *PolicyStore) (PacketStack, error) {
		close(entered)
		<-release
		return nil, errors.New("simulated factory error")
	})

	errCh := make(chan error, 1)
	go func() {
		errCh <- eng.Start(DefaultEngineConfig(30), cb)
	}()

	<-entered
	if dupErr := eng.Start(DefaultEngineConfig(30), cb); !errors.Is(dupErr, ErrAlreadyRunning) {
		close(release)
		t.Fatalf("expected ErrAlreadyRunning while Start is in flight, got %v", dupErr)
	}
	close(release)

	if err := <-errCh; err == nil || !strings.Contains(err.Error(), "simulated factory error") {
		t.Fatalf("expected factory error from first Start, got %v", err)
	}
	if eng.IsRunning() {
		t.Fatalf("engine must not be running after failed Start")
	}

	eng.mu.Lock()
	callbackCleared := eng.callback == nil
	startingCleared := !eng.starting
	eng.mu.Unlock()
	if !callbackCleared || !startingCleared {
		t.Fatalf("expected callback=nil and starting=false after failed Start (callbackCleared=%v startingCleared=%v)", callbackCleared, startingCleared)
	}
}

func TestStopCancelsInFlightStartWithoutResurrection(t *testing.T) {
	cb := &fakeCallback{}
	entered := make(chan struct{})
	release := make(chan struct{})
	fs := &fakeStack{forwardingLive: true}

	eng := NewEngine(func(EngineConfig, HostCallback, *MetricsCollector, *SessionRegistry, *PolicyStore) (PacketStack, error) {
		close(entered)
		<-release
		return fs, nil
	})

	errCh := make(chan error, 1)
	go func() {
		errCh <- eng.Start(DefaultEngineConfig(31), cb)
	}()

	<-entered
	eng.Stop()
	close(release)

	err := <-errCh
	if err == nil || !strings.Contains(err.Error(), "cancelled by concurrent Stop") {
		t.Fatalf("expected concurrent Stop cancellation error, got %v", err)
	}
	if eng.IsRunning() {
		t.Fatalf("engine must not resurrect to running after Stop cancelled in-flight Start")
	}
	if fs.stoppedCount.Load() != 1 {
		t.Fatalf("expected newly constructed stack stopped exactly once, got %d", fs.stoppedCount.Load())
	}

	eng.mu.Lock()
	callbackCleared := eng.callback == nil
	startingCleared := !eng.starting
	stackCleared := eng.stack == nil
	eng.mu.Unlock()
	if !callbackCleared || !startingCleared || !stackCleared {
		t.Fatalf("expected clean state after cancelled Start (cb=%v starting=%v stack=%v)", callbackCleared, startingCleared, stackCleared)
	}
}

func TestSessionClosePanicIsolationAndRepeatedStartStop(t *testing.T) {
	cb := &fakeCallback{}
	var reg *SessionRegistry
	eng := NewEngine(func(_ EngineConfig, _ HostCallback, _ *MetricsCollector, sessions *SessionRegistry, _ *PolicyStore) (PacketStack, error) {
		reg = sessions
		return &fakeStack{forwardingLive: true}, nil
	})

	for cycle := 0; cycle < 3; cycle++ {
		if err := eng.Start(DefaultEngineConfig(32+cycle), cb); err != nil {
			t.Fatalf("cycle %d Start failed: %v", cycle, err)
		}
		var closedCount atomic.Int32
		reg.Register(ActiveConnectionInfo{SessionId: "s-panic", Protocol: "TCP", NetworkId: "net-1"}, func() {
			panic("close-boom")
		})
		reg.Register(ActiveConnectionInfo{SessionId: "s-ok", Protocol: "UDP", NetworkId: "net-1"}, func() {
			closedCount.Add(1)
		})
		if n := reg.CloseAll(); n != 2 {
			t.Fatalf("cycle %d expected CloseAll=2, got %d", cycle, n)
		}
		if closedCount.Load() != 1 {
			t.Fatalf("cycle %d expected remaining session closed despite sibling panic, got %d", cycle, closedCount.Load())
		}
		eng.Stop()
		eng.Stop()
		if eng.IsRunning() {
			t.Fatalf("cycle %d engine must report stopped", cycle)
		}
	}
}

type panicCloseStack struct {
	fakeStack
}

func (p *panicCloseStack) CloseNetworkSessions(string) int {
	panic("close-net-boom")
}

func (p *panicCloseStack) CloseSessionById(string) bool {
	panic("close-sess-boom")
}

func TestCloseCallsIsolateStackPanics(t *testing.T) {
	cb := &fakeCallback{}
	eng := NewEngine(func(EngineConfig, HostCallback, *MetricsCollector, *SessionRegistry, *PolicyStore) (PacketStack, error) {
		return &panicCloseStack{fakeStack: fakeStack{forwardingLive: true}}, nil
	})
	if err := eng.Start(DefaultEngineConfig(40), cb); err != nil {
		t.Fatalf("Start failed: %v", err)
	}
	_ = eng.CloseNetworkSessions("net-wifi")
	_ = eng.CloseSessionById("sess-1")
	eng.Stop()
	var snap MetricsSnapshot
	if err := json.Unmarshal([]byte(eng.GetMetrics()), &snap); err != nil {
		t.Fatalf("invalid metrics JSON: %v", err)
	}
	if snap.EngineErrors < 2 {
		t.Fatalf("expected >=2 recorded engine errors from recovered close panics, got %d", snap.EngineErrors)
	}
}


