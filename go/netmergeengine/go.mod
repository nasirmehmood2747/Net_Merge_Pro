module github.com/nextgenfix/netmergeengine

// Minimum Go version compatible with gVisor netstack and Android NDK r28c gomobile bind.
// CI pins Go 1.24.3. Run `go mod tidy` in an environment with Go installed to generate go.sum.
go 1.24

require (
	// Verified pseudo-version from github.com/google/gvisor (Apache-2.0).
	// gVisor publishes Go-compatible commits via pseudo-versions rather than semver tags.
	gvisor.dev/gvisor v0.0.0-20250503011706-39ed1f5ac29c
)
