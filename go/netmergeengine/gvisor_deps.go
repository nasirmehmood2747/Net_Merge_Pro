//go:build gvisor

package netmergeengine

// Compile-time anchor retaining pinned gVisor packages planned for Phase B3.2
// (TCP/UDP transport forwarders using gonet + waiter). Core IPv4 stack & channel
// endpoint integration live in stack_gvisor.go.
import (
	_ "gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	_ "gvisor.dev/gvisor/pkg/waiter"
)
