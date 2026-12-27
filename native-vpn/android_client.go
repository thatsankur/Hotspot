package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/xen0bit/veepin/openvpn"
)

type clientNetwork struct {
	Address string   `json:"address"`
	Prefix  int      `json:"prefix"`
	DNS     []string `json:"dns"`
	MTU     int      `json:"mtu"`
}

func connect(input config, reader *bufio.Reader) error {
	if _, err := netip.ParseAddr(input.Host); err != nil {
		return errors.New("VPN endpoint must be resolved before connecting")
	}
	packets := &packetStream{input: reader}
	switch input.Protocol {
	case "openvpn":
		return connectOpenVPN(input, packets)
	case "socks5", "http":
		return connectProxy(input, packets)
	default:
		return errors.New("unsupported VPN client protocol")
	}
}

func connectOpenVPN(input config, packets *packetStream) error {
	profile, err := openvpn.ParseInlineConfig(strings.NewReader(input.Profile))
	if err != nil {
		return errors.New("invalid or unsupported inline OpenVPN profile")
	}
	profile.Remote = input.Host
	profile.RemoteCertTLSServer = true
	profile.PacketDevice = packets
	if input.LocalIP.IsValid() {
		profile.LocalIP = net.IP(input.LocalIP.AsSlice())
	}

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	session, result, err := openvpn.Dial(ctx, *profile)
	cancel()
	if err != nil {
		return errors.New("OpenVPN handshake failed")
	}
	defer session.Close()
	prefix, bits := net.IPMask(result.Netmask.To4()).Size()
	if result.AssignedIP.To4() == nil || bits != 32 || prefix < 1 {
		return errors.New("OpenVPN server did not assign an IPv4 address")
	}
	var dns []string
	for _, address := range result.DNS {
		if address.To4() != nil {
			dns = append(dns, address.String())
		}
	}
	mtu := result.MTU
	if mtu < 576 || mtu > 1500 {
		mtu = tunnelMTU
	}
	if err := packets.announce(clientNetwork{
		Address: result.AssignedIP.String(), Prefix: prefix, DNS: dns, MTU: mtu,
	}); err != nil {
		return err
	}
	return session.Wait(context.Background())
}

func connectProxy(input config, packets *packetStream) error {
	if input.Port == 0 {
		return errors.New("invalid proxy port")
	}
	host := netip.MustParseAddr(input.Host)
	address := netip.AddrPortFrom(host, input.Port)
	proxy := proxyEndpoint{protocol: input.Protocol, address: address, source: input.LocalIP}
	dialer := proxy.dialer()
	probe, err := dialer.Dial("tcp", address.String())
	if err != nil {
		return errors.New("could not reach the proxy")
	}
	probe.Close()

	router, err := newPacketRouter("198.18.0.2/32")
	if err != nil {
		return err
	}
	defer router.Close()
	router.dialProxy = proxy.dial
	if err := packets.announce(clientNetwork{
		Address: "198.18.0.2", Prefix: 32, DNS: []string{"1.1.1.1"}, MTU: tunnelMTU,
	}); err != nil {
		return err
	}

	finished := make(chan error, 1)
	go func() {
		buffer := make([]byte, tunnelMTU)
		for {
			n, err := router.Read(buffer)
			if err == nil {
				_, err = packets.Write(buffer[:n])
			}
			if err != nil {
				finished <- err
				packets.Close()
				return
			}
		}
	}()
	buffer := make([]byte, tunnelMTU)
	for {
		n, err := packets.Read(buffer)
		if err != nil {
			select {
			case writerErr := <-finished:
				return writerErr
			default:
				return err
			}
		}
		if _, err := router.Write(buffer[:n]); err != nil {
			return err
		}
	}
}

// The Android process owns the OS tunnel. Bytes crossing these pipes remain
// one packet per frame. Only the native engine writes to stdout.
type packetStream struct {
	input *bufio.Reader
	mu    sync.Mutex
	ready bool
}

func (s *packetStream) Name() string { return "wgrelay-android" }

func (s *packetStream) Close() error { return os.Stdin.Close() }

func (s *packetStream) announce(network clientNetwork) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := json.NewEncoder(os.Stdout).Encode(network); err != nil {
		return err
	}
	s.ready = true
	return nil
}

func (s *packetStream) Read(payload []byte) (int, error) {
	var header [2]byte
	if _, err := io.ReadFull(s.input, header[:]); err != nil {
		return 0, err
	}
	length := int(binary.BigEndian.Uint16(header[:]))
	if length == 0 || length > len(payload) {
		return 0, errors.New("invalid tunnel packet size")
	}
	return io.ReadFull(s.input, payload[:length])
}

func (s *packetStream) Write(payload []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.ready {
		return len(payload), nil
	}
	if len(payload) == 0 || len(payload) > 65535 {
		return 0, errors.New("invalid tunnel packet size")
	}
	var header [2]byte
	binary.BigEndian.PutUint16(header[:], uint16(len(payload)))
	if _, err := os.Stdout.Write(header[:]); err != nil {
		return 0, err
	}
	return os.Stdout.Write(payload)
}
