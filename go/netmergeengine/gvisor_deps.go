//go:build gvisor

package netmergeengine

// Compile-only dependency anchor for Phase A1.1 CI verification.
// IMPORTANT: None of these gVisor APIs are called at runtime yet — they are blank imports
// strictly to verify that the pinned Apache-2.0 gVisor netstack packages resolve and compile
// under Go 1.24.3 + Android NDK r28c before Phase B implements the TUN -> gVisor loop.
import (
	_ "gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	_ "gvisor.dev/gvisor/pkg/tcpip/link/fdbased"
	_ "gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	_ "gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	_ "gvisor.dev/gvisor/pkg/tcpip/stack"
	_ "gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	_ "gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	_ "gvisor.dev/gvisor/pkg/waiter"
)
