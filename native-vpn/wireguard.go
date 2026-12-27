package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"sync"
	"sync/atomic"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun"
)

func serveWireGuard(ctx context.Context, router *packetRouter, input config) error {
	packetDevice := &wireGuardPackets{router: router, events: make(chan tun.Event)}
	bind := &hotspotBind{address: input.ListenIP}
	server := device.NewDevice(packetDevice, bind, device.NewLogger(device.LogLevelSilent, ""))
	defer server.Close()
	if err := server.IpcSet(fmt.Sprintf("listen_port=%d\n%s", input.Port, input.WireGuard)); err != nil {
		return err
	}
	if err := server.Up(); err != nil {
		return err
	}
	fmt.Println("READY")
	<-ctx.Done()
	return nil
}

type wireGuardPackets struct {
	router *packetRouter
	events chan tun.Event
	once   sync.Once
}

func (d *wireGuardPackets) File() *os.File           { return nil }
func (d *wireGuardPackets) MTU() (int, error)        { return tunnelMTU, nil }
func (d *wireGuardPackets) Name() (string, error)    { return "wg-hotspot", nil }
func (d *wireGuardPackets) Events() <-chan tun.Event { return d.events }
func (d *wireGuardPackets) BatchSize() int           { return 1 }

func (d *wireGuardPackets) Close() error {
	d.once.Do(func() { close(d.events) })
	return d.router.Close()
}

func (d *wireGuardPackets) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	n, err := d.router.Read(bufs[0][offset:])
	if err != nil {
		return 0, err
	}
	sizes[0] = n
	return 1, nil
}

func (d *wireGuardPackets) Write(bufs [][]byte, offset int) (int, error) {
	for i, packet := range bufs {
		if _, err := d.router.Write(packet[offset:]); err != nil {
			return i, err
		}
	}
	return len(bufs), nil
}

type hotspotBind struct {
	address netip.Addr
	socket  atomic.Pointer[net.UDPConn]
}

func (b *hotspotBind) Open(port uint16) ([]conn.ReceiveFunc, uint16, error) {
	socket, err := net.ListenUDP("udp4", net.UDPAddrFromAddrPort(netip.AddrPortFrom(b.address, port)))
	if err != nil {
		return nil, 0, err
	}
	if !b.socket.CompareAndSwap(nil, socket) {
		socket.Close()
		return nil, 0, conn.ErrBindAlreadyOpen
	}
	receive := func(packets [][]byte, sizes []int, endpoints []conn.Endpoint) (int, error) {
		n, source, err := socket.ReadFromUDPAddrPort(packets[0])
		if err != nil {
			return 0, err
		}
		sizes[0] = n
		endpoints[0] = &conn.StdNetEndpoint{AddrPort: source}
		return 1, nil
	}
	return []conn.ReceiveFunc{receive}, uint16(socket.LocalAddr().(*net.UDPAddr).Port), nil
}

func (b *hotspotBind) Close() error {
	if socket := b.socket.Swap(nil); socket != nil {
		return socket.Close()
	}
	return nil
}

func (b *hotspotBind) SetMark(mark uint32) error {
	if mark != 0 {
		return errors.New("socket marking is unavailable")
	}
	return nil
}

func (b *hotspotBind) BatchSize() int { return 1 }

func (b *hotspotBind) Send(packets [][]byte, endpoint conn.Endpoint) error {
	destination, ok := endpoint.(*conn.StdNetEndpoint)
	if !ok {
		return conn.ErrWrongEndpointType
	}
	socket := b.socket.Load()
	if socket == nil {
		return net.ErrClosed
	}
	for _, packet := range packets {
		if _, err := socket.WriteToUDPAddrPort(packet, destination.AddrPort); err != nil {
			return err
		}
	}
	return nil
}

func (b *hotspotBind) ParseEndpoint(input string) (conn.Endpoint, error) {
	address, err := netip.ParseAddrPort(input)
	if err != nil {
		return nil, err
	}
	return &conn.StdNetEndpoint{AddrPort: address}, nil
}
