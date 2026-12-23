//go:build with_mpquic

package main

import "C"

import (
	mp "github.com/metacubex/mihomo/adapter/outbound/mpquic"
	"github.com/metacubex/mihomo/common/underlay"
)

//export notifyNetworkChanged
func notifyNetworkChanged(available C.int) {
	online := available != 0
	underlay.Change(online)
	mp.NotifyUnderlay(online)
}
