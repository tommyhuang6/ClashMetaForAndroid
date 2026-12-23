//go:build !with_mpquic

package main

import "C"

//export notifyNetworkChanged
func notifyNetworkChanged(available C.int) {}
