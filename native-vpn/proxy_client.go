package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strings"
	"time"
)

type proxyEndpoint struct {
	protocol string
	address  netip.AddrPort
	source   netip.Addr
}

func (p proxyEndpoint) dialer() net.Dialer {
	d := net.Dialer{Timeout: 8 * time.Second, KeepAlive: 30 * time.Second}
	if p.source.IsValid() {
		d.LocalAddr = &net.TCPAddr{IP: net.IP(p.source.AsSlice())}
	}
	return d
}

func (p proxyEndpoint) dial(ctx context.Context, destination netip.AddrPort) (net.Conn, error) {
	dialer := p.dialer()
	conn, err := dialer.DialContext(ctx, "tcp", p.address.String())
	if err != nil {
		return nil, err
	}
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	conn.SetDeadline(time.Now().Add(8 * time.Second))
	if p.protocol == "socks5" {
		err = socksConnect(conn, destination)
	} else {
		conn, err = httpConnect(conn, destination)
	}
	if err != nil {
		conn.Close()
		return nil, err
	}
	conn.SetDeadline(time.Time{})
	return conn, nil
}

func socksConnect(conn net.Conn, destination netip.AddrPort) error {
	if _, err := conn.Write([]byte{5, 1, 0}); err != nil {
		return err
	}
	var method [2]byte
	if _, err := io.ReadFull(conn, method[:]); err != nil {
		return err
	}
	if method != [2]byte{5, 0} {
		return errors.New("SOCKS5 no-auth negotiation failed")
	}
	ip := destination.Addr().As4()
	request := []byte{5, 1, 0, 1, ip[0], ip[1], ip[2], ip[3], byte(destination.Port() >> 8), byte(destination.Port())}
	if _, err := conn.Write(request); err != nil {
		return err
	}
	var reply [4]byte
	if _, err := io.ReadFull(conn, reply[:]); err != nil {
		return err
	}
	if reply[0] != 5 || reply[1] != 0 || reply[2] != 0 {
		return errors.New("SOCKS5 CONNECT rejected")
	}
	length := 0
	switch reply[3] {
	case 1:
		length = 4
	case 4:
		length = 16
	case 3:
		var size [1]byte
		if _, err := io.ReadFull(conn, size[:]); err != nil {
			return err
		}
		length = int(size[0])
	default:
		return errors.New("invalid SOCKS5 address type")
	}
	_, err := io.CopyN(io.Discard, conn, int64(length+2))
	return err
}

type bufferedProxyConn struct {
	net.Conn
	reader *bufio.Reader
}

func (c *bufferedProxyConn) Read(p []byte) (int, error) { return c.reader.Read(p) }

func (c *bufferedProxyConn) CloseWrite() error {
	return c.Conn.(*net.TCPConn).CloseWrite()
}

func httpConnect(conn net.Conn, destination netip.AddrPort) (net.Conn, error) {
	if _, err := fmt.Fprintf(conn, "CONNECT %s HTTP/1.1\r\nHost: %s\r\n\r\n", destination, destination); err != nil {
		return conn, err
	}
	reader := bufio.NewReader(conn)
	line, err := reader.ReadSlice('\n')
	if err != nil {
		return conn, err
	}
	fields := strings.Fields(string(line))
	if len(fields) < 2 || !strings.HasPrefix(fields[0], "HTTP/1.") || fields[1] != "200" {
		return conn, errors.New("HTTP CONNECT rejected")
	}
	for total := len(line); total < 16*1024; total += len(line) {
		line, err = reader.ReadSlice('\n')
		if err != nil {
			return conn, err
		}
		if string(line) == "\r\n" {
			return &bufferedProxyConn{Conn: conn, reader: reader}, nil
		}
	}
	return conn, errors.New("HTTP CONNECT response headers are too large")
}

// SOCKS5 CONNECT and HTTP CONNECT are TCP endpoints. Convert outbound DNS
// datagrams to length-prefixed DNS-over-TCP without dialing a resolver directly.
func (r *packetRouter) forwardProxyDNS(client net.Conn, destination netip.AddrPort) {
	question := make([]byte, 4096)
	for {
		client.SetReadDeadline(time.Now().Add(15 * time.Second))
		length, err := client.Read(question)
		if err != nil || length < 12 {
			return
		}
		ctx, cancel := context.WithTimeout(r.ctx, 8*time.Second)
		response, err := r.proxyDNSQuery(ctx, destination, question[:length])
		cancel()
		if err == nil {
			client.SetWriteDeadline(time.Now().Add(3 * time.Second))
			if _, err := client.Write(response); err != nil {
				return
			}
		}
	}
}

func (r *packetRouter) proxyDNSQuery(ctx context.Context, destination netip.AddrPort, question []byte) ([]byte, error) {
	conn, err := r.dialProxy(ctx, destination)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	deadline, _ := ctx.Deadline()
	conn.SetDeadline(deadline)
	var size [2]byte
	binary.BigEndian.PutUint16(size[:], uint16(len(question)))
	if _, err := conn.Write(append(size[:], question...)); err != nil {
		return nil, err
	}
	if _, err := io.ReadFull(conn, size[:]); err != nil {
		return nil, err
	}
	response := make([]byte, int(binary.BigEndian.Uint16(size[:])))
	_, err = io.ReadFull(conn, response)
	return response, err
}
