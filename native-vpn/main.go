package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net"
	"net/netip"
	"os"
	"os/signal"
	"syscall"

	"github.com/xen0bit/veepin/openvpn"
)

type config struct {
	Protocol  string     `json:"protocol"`
	ListenIP  netip.Addr `json:"listenIp"`
	Port      uint16     `json:"port"`
	Subnet    string     `json:"subnet"`
	WireGuard string     `json:"wireGuard"`
	CA        string     `json:"ca"`
	Cert      string     `json:"cert"`
	Key       string     `json:"key"`
	Client    string     `json:"client"`
	Profile   string     `json:"profile"`
	Host      string     `json:"host"`
	LocalIP   netip.Addr `json:"localIp"`
}

func main() {
	log.SetFlags(0)
	if len(os.Args) != 2 {
		log.Fatal("Expected a VPN command")
	}
	if err := run(os.Args[1]); err != nil {
		log.Print(err)
		os.Exit(1)
	}
}

func run(command string) error {
	// A client sends a JSON line first, then framed IP packets on the same pipe.
	reader := bufio.NewReader(os.Stdin)
	if command == "connect" {
		line, err := reader.ReadBytes('\n')
		if err != nil {
			return err
		}
		var input config
		if err := json.Unmarshal(line, &input); err != nil {
			return err
		}
		return connect(input, reader)
	}
	var input config
	if command != "openvpn-init" {
		if err := json.NewDecoder(os.Stdin).Decode(&input); err != nil {
			return err
		}
	}
	switch command {
	case "openvpn-init":
		return createAuthority(os.Stdout)
	case "openvpn-client":
		return createClient(input, os.Stdout)
	case "serve":
		return serve(input)
	default:
		return fmt.Errorf("Unknown VPN command")
	}
}

func serve(input config) error {
	if !input.ListenIP.Is4() || input.ListenIP.IsUnspecified() || input.Port == 0 {
		return fmt.Errorf("Invalid hotspot address or listener port")
	}
	router, err := newPacketRouter(input.Subnet)
	if err != nil {
		return err
	}
	defer router.Close()
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	switch input.Protocol {
	case "wireguard":
		return serveWireGuard(ctx, router, input)
	case "openvpn":
		return serveOpenVPN(ctx, router, input)
	default:
		return fmt.Errorf("Unsupported VPN protocol")
	}
}

func serveOpenVPN(ctx context.Context, router *packetRouter, input config) error {
	ready := make(chan struct{})
	server, err := openvpn.NewServer(openvpn.ServerConfig{
		PacketDevice: router,
		OnListening: func() {
			close(ready)
			fmt.Println("READY")
		},
		ListenIP:   input.ListenIP.String(),
		ListenPort: int(input.Port),
		Pool:       input.Subnet,
		MTU:        tunnelMTU,
		DNS:        []net.IP{net.ParseIP("1.1.1.1")},
		CA:         []byte(input.CA),
		Cert:       []byte(input.Cert),
		Key:        []byte(input.Key),
	})
	if err != nil {
		return err
	}
	defer server.Close()
	go func() {
		select {
		case <-ready:
			<-ctx.Done()
			server.Close()
		case <-ctx.Done():
		}
	}()
	return server.ListenAndServe()
}
