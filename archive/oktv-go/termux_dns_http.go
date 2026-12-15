package main

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"time"
)

// termuxDNSServers bypass broken Android/Termux resolv.conf setups such as [::1]:53.
var termuxDNSServers = []string{"223.5.5.5:53", "119.29.29.29:53", "8.8.8.8:53"}

var termuxDNSBypassTransport = &http.Transport{
	DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
		host, port, _ := net.SplitHostPort(addr)
		resolver := &net.Resolver{
			PreferGo: true,
			Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
				dialer := net.Dialer{Timeout: 2 * time.Second}
				for _, srv := range termuxDNSServers {
					conn, err := dialer.DialContext(ctx, "udp", srv)
					if err == nil {
						logMsg("DNS", "%s - %s", srv, host)
						return conn, nil
					}
				}
				return nil, fmt.Errorf("no Termux DNS bypass servers available")
			},
		}

		ips, err := resolver.LookupHost(ctx, host)
		if err != nil {
			return nil, err
		}
		dialer := net.Dialer{}
		return dialer.DialContext(ctx, network, net.JoinHostPort(ips[0], port))
	},
}

func newTermuxDNSBypassHTTPClient(timeout time.Duration) *http.Client {
	return &http.Client{
		Timeout:   timeout,
		Transport: termuxDNSBypassTransport,
	}
}
