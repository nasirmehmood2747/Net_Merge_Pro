//go:build !gvisor || !unix

package netmergeengine

const isGVisorBuild = false

func defaultPacketStackFactory() PacketStackFactory {
	return phaseA1UnimplementedFactory
}

func buildEngineInfo() EngineInfo {
	return EngineInfo{
		Version:               PhaseVersion,
		Phase:                 "Phase A1.4 (Foundation Only — API Contract 1.0.0 Frozen)",
		StackBackend:          "gvisor-netstack-planned",
		ForwardingImplemented: false,
		SupportsIpv6:          false,
		DefaultMtu:            DefaultMTU,
		Requires16KbAlignment: true,
		ApplicationIdTarget:   "com.nextgenfix.netmergepro",
	}
}
