module github.com/nextgenfix/netmergeengine

// Minimum Go version compatible with gVisor netstack, pinned golang.org/x/mobile,
// and Android NDK r28c gomobile bind. CI pins Go 1.24.3.
go 1.24

require (
	// Pinned golang.org/x/mobile commit (latest Go 1.24-compatible; go 1.24.0).
	// Required by cmd/gobind to locate golang.org/x/mobile/bind and bind/java support files.
	// Retained across `go mod tidy` via tools.go (//go:build tools).
	golang.org/x/mobile v0.0.0-20260209203831-923679eb55af

	// Verified pseudo-version from github.com/google/gvisor (Apache-2.0).
	// Currently blank-imported only under //go:build gvisor (no runtime stack integration yet).
	gvisor.dev/gvisor v0.0.0-20250503011706-39ed1f5ac29c
)
