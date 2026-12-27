package main

import (
	"context"
	"io"
	"net"
	"net/netip"
	"sync"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
)

const tunnelMTU = 1280
const maxFlows = 128

// packetRouter converts IPv4 TCP and UDP packets from a VPN into ordinary
// Android sockets. The Android kernel handles local and mobile destinations.
type packetRouter struct {
	ctx       context.Context
	cancel    context.CancelFunc
	network   *stack.Stack
	endpoint  *channel.Endpoint
	subnet    netip.Prefix
	permits   chan struct{}
	closeOnce sync.Once
	dialProxy func(context.Context, netip.AddrPort) (net.Conn, error)
}

func newPacketRouter(cidr string) (*packetRouter, error) {
	subnet, err := netip.ParsePrefix(cidr)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithCancel(context.Background())
	endpoint := channel.New(256, tunnelMTU, "")
	network := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	router := &packetRouter{
		ctx: ctx, cancel: cancel, network: network, endpoint: endpoint,
		subnet: subnet, permits: make(chan struct{}, maxFlows),
	}
	if err := network.CreateNIC(1, endpoint); err != nil {
		router.Close()
		return nil, &net.OpError{Op: "create VPN router", Err: routerError(err.String())}
	}
	network.SetRouteTable([]tcpip.Route{{Destination: headerAny(), NIC: 1}})
	network.SetPromiscuousMode(1, true)
	network.SetSpoofing(1, true)
	network.SetTransportProtocolHandler(tcp.ProtocolNumber, tcp.NewForwarder(network, 0, maxFlows, router.tcp).HandlePacket)
	network.SetTransportProtocolHandler(udp.ProtocolNumber, udp.NewForwarder(network, router.udp).HandlePacket)
	return router, nil
}

type routerError string

func (e routerError) Error() string { return string(e) }

func headerAny() tcpip.Subnet {
	return tcpip.AddressWithPrefix{Address: tcpip.AddrFrom4([4]byte{})}.Subnet()
}

func (r *packetRouter) Name() string { return "android-userspace" }

func (r *packetRouter) Read(dst []byte) (int, error) {
	packet := r.endpoint.ReadContext(r.ctx)
	if packet == nil {
		return 0, io.EOF
	}
	defer packet.DecRef()
	view := packet.ToView()
	defer view.Release()
	if len(dst) < view.Size() {
		return 0, io.ErrShortBuffer
	}
	return copy(dst, view.AsSlice()), nil
}

func (r *packetRouter) Write(payload []byte) (int, error) {
	if r.ctx.Err() != nil {
		return 0, net.ErrClosed
	}
	if len(payload) < 20 || payload[0]>>4 != 4 {
		return len(payload), nil
	}
	packet := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData(append([]byte(nil), payload...)),
	})
	r.endpoint.InjectInbound(ipv4.ProtocolNumber, packet)
	packet.DecRef()
	return len(payload), nil
}

func (r *packetRouter) Close() error {
	r.closeOnce.Do(func() {
		r.cancel()
		r.network.Close()
		r.endpoint.Close()
	})
	return nil
}

func (r *packetRouter) destination(id stack.TransportEndpointID) (netip.AddrPort, bool) {
	ip, ok := netip.AddrFromSlice(id.LocalAddress.AsSlice())
	if !ok || !ip.Is4() || ip.IsUnspecified() || ip.IsLoopback() ||
		ip.IsMulticast() || ip.IsLinkLocalUnicast() || r.subnet.Contains(ip) || id.LocalPort == 0 {
		return netip.AddrPort{}, false
	}
	return netip.AddrPortFrom(ip, id.LocalPort), true
}

func (r *packetRouter) admit() bool {
	select {
	case r.permits <- struct{}{}:
		return true
	default:
		return false
	}
}

func (r *packetRouter) tcp(request *tcp.ForwarderRequest) {
	destination, ok := r.destination(request.ID())
	if !ok || !r.admit() {
		request.Complete(true)
		return
	}
	defer func() { <-r.permits }()
	var queue waiter.Queue
	endpoint, err := request.CreateEndpoint(&queue)
	if err != nil {
		request.Complete(true)
		return
	}
	request.Complete(false)
	client := gonet.NewTCPConn(&queue, endpoint)
	defer client.Close()
	dial := r.dialProxy
	if dial == nil {
		dialer := net.Dialer{Timeout: 8 * time.Second, KeepAlive: 30 * time.Second}
		dial = func(ctx context.Context, addr netip.AddrPort) (net.Conn, error) {
			return dialer.DialContext(ctx, "tcp4", addr.String())
		}
	}
	remote, errDial := dial(r.ctx, destination)
	if errDial != nil {
		return
	}
	defer remote.Close()
	r.pipe(client, remote)
}

func (r *packetRouter) udp(request *udp.ForwarderRequest) {
	destination, ok := r.destination(request.ID())
	if !ok || (r.dialProxy != nil && destination.Port() != 53) || !r.admit() {
		return
	}
	var queue waiter.Queue
	endpoint, err := request.CreateEndpoint(&queue)
	if err != nil {
		<-r.permits
		return
	}
	go func() {
		defer func() { <-r.permits }()
		client := gonet.NewUDPConn(&queue, endpoint)
		defer client.Close()
		if r.dialProxy != nil {
			r.forwardProxyDNS(client, destination)
			return
		}
		dialer := net.Dialer{Timeout: 5 * time.Second}
		remote, err := dialer.DialContext(r.ctx, "udp4", destination.String())
		if err != nil {
			return
		}
		defer remote.Close()
		r.pipe(client, remote)
	}()
}

func (r *packetRouter) pipe(left, right net.Conn) {
	stop := context.AfterFunc(r.ctx, func() {
		left.Close()
		right.Close()
	})
	defer stop()
	done := make(chan struct{})
	go func() {
		defer close(done)
		pump(right, left)
	}()
	pump(left, right)
	<-done
}

func pump(destination, source net.Conn) {
	data := make([]byte, 64*1024)
	for {
		source.SetReadDeadline(time.Now().Add(60 * time.Second))
		n, readErr := source.Read(data)
		if n > 0 {
			destination.SetWriteDeadline(time.Now().Add(60 * time.Second))
			if _, err := destination.Write(data[:n]); err != nil {
				source.Close()
				destination.Close()
				return
			}
		}
		if readErr == io.EOF {
			if half, ok := destination.(interface{ CloseWrite() error }); ok {
				half.CloseWrite()
				return
			}
		}
		if readErr != nil {
			source.Close()
			destination.Close()
			return
		}
	}
}
