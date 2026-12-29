module libgocryptfs/v2/remotegocryptfs

go 1.26.0

require (
	golang.org/x/net v0.60.0
	libgocryptfs/v2 v2.0.0
)

require (
	github.com/aperturerobotics/jacobsa-crypto v1.1.0 // indirect
	github.com/rfjakob/eme v1.2.0 // indirect
	golang.org/x/crypto v0.58.0 // indirect
	golang.org/x/sys v0.49.0 // indirect
	golang.org/x/text v0.43.0 // indirect
)

// The module path deliberately lives under libgocryptfs/v2 so that Go's
// internal package rule allows importing libgocryptfs/v2/internal/... (the
// gocryptfs crypto packages) without forking the submodule.
replace libgocryptfs/v2 => ../libgocryptfs
