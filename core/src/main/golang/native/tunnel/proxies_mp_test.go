//go:build with_mpquic

package tunnel

import (
	"testing"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outbound"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/adapter/provider"
	C "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/tunnel"
)

type testSharedPath struct{ C.ProxyAdapter }

func (*testSharedPath) ActivePathName(string) string { return "Relay" }

func TestSharedSelectionSnapshot(t *testing.T) {
	source := func(members ...C.Proxy) []P.ProxyProvider {
		p, err := provider.NewCompatibleProvider("group", members, provider.NewHealthCheck(members, "", 0, 0, true, nil))
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = p.Close() })
		return []P.ProxyProvider{p}
	}
	leaf := adapter.NewProxy(outbound.NewBase(outbound.BaseOption{Name: "Primary"}))
	f, err := outboundgroup.NewFallback(outboundgroup.GroupCommonOption{Name: "Auto"}, outboundgroup.FallbackOption{}, leaf, source(leaf))
	if err != nil {
		t.Fatal(err)
	}
	auto := adapter.NewProxy(f)
	s, err := outboundgroup.NewSelector(outboundgroup.GroupCommonOption{Name: "Test"}, outboundgroup.SelectorOption{}, leaf, source(auto, leaf))
	if err != nil {
		t.Fatal(err)
	}
	old, providers := tunnel.UpdateProxies(map[string]C.Proxy{"Test": adapter.NewProxy(s), "Auto": auto}, nil)
	defer tunnel.UpdateProxies(old, providers)
	if QueryProxyGroup("Test", Default, nil).MPQUICPath != nil {
		t.Fatal("ordinary selector reported a session")
	}
	tr := &testSharedPath{leaf.Adapter()}
	f.BindMPQUIC(tr)
	s.BindSharedSession(tr, map[string]int{"Auto": -1, "Primary": 0}, func(int) {})
	if !PatchSelector("Test", "Primary") || PatchSelector("Test", "expired") {
		t.Fatal("incorrect selection result")
	}
	g := QueryProxyGroup("Test", Default, nil)
	if g.Now != "Primary" || g.MPQUICPath == nil || *g.MPQUICPath != "Relay" {
		t.Fatal("selector preference and active transport must stay distinct")
	}
}
