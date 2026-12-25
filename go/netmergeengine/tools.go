//go:build tools

package netmergeengine

// Retain golang.org/x/mobile/bind and bind/java in go.mod across `go mod tidy`.
// cmd/gobind invokes `packages.Load` on both packages during `gomobile bind` to copy
// Seq.java, seq.go.support, and seq_android.{c,go,h} into the generated AAR bindings.
// Because this file uses the `tools` build tag, it is excluded from runtime binaries.
import (
	_ "golang.org/x/mobile/bind"
	_ "golang.org/x/mobile/bind/java"
)
