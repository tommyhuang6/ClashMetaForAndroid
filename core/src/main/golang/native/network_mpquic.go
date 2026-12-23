//go:build with_mpquic

package main

import "C"

import mp "github.com/metacubex/mihomo/adapter/outbound/mpquic"

//export notifyNetworkChanged
func notifyNetworkChanged() { mp.NotifyNetworkChange() }
