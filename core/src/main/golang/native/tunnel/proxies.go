package tunnel

import (
	"sort"
	"strings"

	"github.com/dlclark/regexp2"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
)

type SortMode int

const (
	Default SortMode = iota
	Title
	Delay
)

type Proxy struct {
	Name     string `json:"name"`
	Title    string `json:"title"`
	Subtitle string `json:"subtitle"`
	Type     string `json:"type"`
	Delay    int    `json:"delay"`
	IsGroup  bool   `json:"isGroup"`
}

type ProxyGroup struct {
	Type    string   `json:"type"`
	Now     string   `json:"now"`
	Proxies []*Proxy `json:"proxies"`

	// Keep Now as the direct member used for selection and highlighting.
	MPQUICPath      *string `json:"mpquicPath,omitempty"`
	MPQUICPreferred string  `json:"mpquicPreferred,omitempty"`
}

type mpquicFallback interface {
	MPQUICEnabled() bool
	MPQUICPath() string
	MPQUICPreferred() string
}

type sortableProxyList struct {
	list []*Proxy
	less func(a, b *Proxy) bool
}

func (s *sortableProxyList) Len() int {
	return len(s.list)
}

func (s *sortableProxyList) Less(i, j int) bool {
	return s.less(s.list[i], s.list[j])
}

func (s *sortableProxyList) Swap(i, j int) {
	s.list[i], s.list[j] = s.list[j], s.list[i]
}

func QueryProxyGroupNames(excludeNotSelectable bool) []string {
	mode := tunnel.Mode()

	if mode == tunnel.Direct {
		return []string{}
	}

	global := tunnel.Proxies()["GLOBAL"].Adapter().(outboundgroup.ProxyGroup)
	proxies := global.Providers()[0].Proxies()
	result := make([]string, 0, len(proxies)+1)

	if mode == tunnel.Global {
		result = append(result, "GLOBAL")
	}

	for _, p := range proxies {
		if g, ok := p.Adapter().(outboundgroup.ProxyGroup); ok {
			if !excludeNotSelectable || p.Type() == C.Selector {
				if g.Hidden() {
					continue
				}
				result = append(result, p.Name())
			}
		}
	}

	return result
}

func QueryProxyGroup(name string, sortMode SortMode, uiSubtitlePattern *regexp2.Regexp) *ProxyGroup {
	p := tunnel.Proxies()[name]

	if p == nil {
		log.Warnln("Query group `%s`: not found", name)

		return nil
	}

	g, ok := p.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		log.Warnln("Query group `%s`: invalid type %s", name, p.Type().String())

		return nil
	}

	members := g.Proxies()
	proxies := convertProxies(members, uiSubtitlePattern, healthCheckURL(g))
	// 	proxies := collectProviders(g.Providers(), uiSubtitlePattern)

	switch sortMode {
	case Title:
		wrapper := &sortableProxyList{
			list: proxies,
			less: func(a, b *Proxy) bool {
				return strings.Compare(a.Title, b.Title) < 0
			},
		}

		sort.Sort(wrapper)
	case Delay:
		wrapper := &sortableProxyList{
			list: proxies,
			less: func(a, b *Proxy) bool {
				return a.Delay < b.Delay
			},
		}

		sort.Sort(wrapper)
	case Default:
	default:
	}

	result := &ProxyGroup{
		Type:    g.Type().String(),
		Now:     g.Now(),
		Proxies: proxies,
	}
	if mp, ok := g.(mpquicFallback); ok && mp.MPQUICEnabled() {
		path := mp.MPQUICPath()
		result.MPQUICPath = &path
		if path == "" {
			result.MPQUICPreferred = mp.MPQUICPreferred()
		}
	} else if shared, ok := g.(interface{ SharesMPQUIC(string, string) bool }); ok {
		// Only the owning fallback reports the validated path. The selector's
		// Now field remains the requested member, including during validation.
		for _, member := range members {
			if member.Type() != C.Fallback || !shared.SharesMPQUIC(result.Now, member.Name()) {
				continue
			}
			if owner, ok := member.Adapter().(mpquicFallback); ok && owner.MPQUICEnabled() {
				path := owner.MPQUICPath()
				result.MPQUICPath = &path
				break
			}
		}
	}
	return result
}

func PatchSelector(selector, name string) bool {
	proxies := tunnel.Proxies()
	p := proxies[selector]

	if p == nil {
		log.Warnln("Patch selector `%s`: not found", selector)

		return false
	}

	g, ok := p.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		log.Warnln("Patch selector `%s`: invalid type %s", selector, p.Type().String())

		return false
	}

	s, ok := g.(outboundgroup.SelectAble)
	if !ok {
		log.Warnln("Patch selector `%s`: invalid type %s", selector, p.Type().String())

		return false
	}

	// Changing a path inside an MP session, or reselecting that same
	// session, must not tear down its existing streams.
	mp, _ := g.(mpquicFallback)
	keep := false
	if shared, ok := g.(interface{ SharesMPQUIC(string, string) bool }); ok {
		keep = shared.SharesMPQUIC(g.Now(), name)
	}
	if target := proxies[name]; g.Type() == C.Selector && target != nil && target.Type() == C.Fallback && g.Now() == name {
		mp, _ = target.Adapter().(mpquicFallback)
	}
	if err := s.Set(name); err != nil {
		log.Warnln("Patch selector `%s`: %s", selector, err.Error())
		return false
	}

	log.Infoln("Patch selector %s -> %s", selector, name)

	if !keep && (mp == nil || !mp.MPQUICEnabled()) {
		closeConnByGroup(selector)
	}

	return true
}

func healthCheckURL(g outboundgroup.ProxyGroup) string {
	for _, pd := range g.Providers() {
		if url := pd.HealthCheckURL(); url != "" {
			return url
		}
	}
	return ""
}

// Read existing samples only. A URL-test group can display the selected
// member when both check the same endpoint. A fallback (including MPQUIC)
// is a separate transport measurement and must never inherit that value.
func displayDelay(p C.Proxy, preferred string) int {
	if group, ok := p.Adapter().(*outboundgroup.URLTest); ok && preferred != "" && healthCheckURL(group) == preferred {
		if member := group.Unwrap(nil, false); member != nil {
			return int(member.LastDelayForTestUrl(preferred))
		}
	}

	histories := p.ExtraDelayHistories()
	if _, ok := histories[preferred]; preferred != "" && ok {
		return int(p.LastDelayForTestUrl(preferred))
	}
	// Mixed provider groups may have no common URL. Use the newest record
	// (including failure), not the first entry of a randomly ordered map.
	var latest C.DelayHistory
	for url, state := range histories {
		if url == "" || len(state.History) == 0 {
			continue
		}
		last := state.History[len(state.History)-1]
		if last.Time.After(latest.Time) || (last.Time.Equal(latest.Time) && url < preferred) {
			latest, preferred = last, url
		}
	}
	return int(p.LastDelayForTestUrl(preferred))
}

func convertProxies(proxies []C.Proxy, uiSubtitlePattern *regexp2.Regexp, preferred string) []*Proxy {
	result := make([]*Proxy, 0, 128)

	for _, p := range proxies {
		name := p.Name()
		title := name
		subtitle := p.Type().String()

		if uiSubtitlePattern != nil {
			if _, ok := p.Adapter().(outboundgroup.ProxyGroup); !ok {
				runes := []rune(name)
				match, err := uiSubtitlePattern.FindRunesMatch(runes)
				if err == nil && match != nil {
					title = string(runes[:match.Index]) + string(runes[match.Index+match.Length:])
					subtitle = string(runes[match.Index : match.Index+match.Length])
				}
			}
		}
		_, isGroup := p.Adapter().(outboundgroup.ProxyGroup)

		result = append(result, &Proxy{
			Name:     name,
			Title:    strings.TrimSpace(title),
			Subtitle: strings.TrimSpace(subtitle),
			Type:     p.Type().String(),
			Delay:    displayDelay(p, preferred),
			IsGroup:  isGroup,
		})
	}
	return result
}

func collectProviders(providers []provider.ProxyProvider, uiSubtitlePattern *regexp2.Regexp) []*Proxy {
	result := make([]*Proxy, 0, 128)

	for _, p := range providers {
		for _, px := range p.Proxies() {
			name := px.Name()
			title := name
			subtitle := px.Type().String()

			if uiSubtitlePattern != nil {
				if _, ok := px.Adapter().(outboundgroup.ProxyGroup); !ok {
					runes := []rune(name)
					match, err := uiSubtitlePattern.FindRunesMatch(runes)
					if err == nil && match != nil {
						title = string(runes[:match.Index]) + string(runes[match.Index+match.Length:])
						subtitle = string(runes[match.Index : match.Index+match.Length])
					}
				}
			}

			_, isGroup := px.Adapter().(outboundgroup.ProxyGroup)

			result = append(result, &Proxy{
				Name:     name,
				Title:    strings.TrimSpace(title),
				Subtitle: strings.TrimSpace(subtitle),
				Type:     px.Type().String(),
				Delay:    displayDelay(px, p.HealthCheckURL()),
				IsGroup:  isGroup,
			})
		}
	}

	return result
}
