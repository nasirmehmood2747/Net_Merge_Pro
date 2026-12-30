module github.com/nextgenfix/netmergeengine

// Minimum Go version compatible with gVisor netstack, pinned golang.org/x/mobile,
// and Android NDK r28c gomobile bind. CI pins Go 1.24.3.
go 1.24.0

toolchain go1.24.3

require (
	// Pinned golang.org/x/mobile commit (latest Go 1.24-compatible; go 1.24.0).
	// Required by cmd/gobind to locate golang.org/x/mobile/bind and bind/java support files.
	// Retained across `go mod tidy` via tools.go (//go:build tools).
	golang.org/x/mobile v0.0.0-20260209203831-923679eb55af

	// Portable syscall wrappers (Dup, Pipe2, Poll, CloseOnExec) across Linux & Android arm64/amd64.
	// Already pinned in go.sum; promoted to direct require for tun_pump.go.
	golang.org/x/sys v0.41.0

	// Verified pseudo-version from github.com/google/gvisor (Apache-2.0).
	// Phase B3.1 uses gVisor for the IPv4-only stack core & TUN pump under //go:build gvisor.
	gvisor.dev/gvisor v0.0.0-20250503011706-39ed1f5ac29c
)

require (
	github.com/google/btree v1.1.2 // indirect
	golang.org/x/mod v0.33.0 // indirect
	golang.org/x/sync v0.19.0 // indirect
	golang.org/x/time v0.7.0 // indirect
	golang.org/x/tools v0.42.0 // indirect
)
