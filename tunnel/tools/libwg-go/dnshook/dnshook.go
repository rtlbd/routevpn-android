/* SPDX-License-Identifier: Apache-2.0 */

// Package dnshook hands DNS queries to the app instead of the VPN server.
//
// Android lets a VPN announce DNS servers only by IP address. For DNS over TLS or HTTPS the tunnel
// announces Address, which exists nowhere: Wrap takes the UDP packets apps send to its port 53 out
// of the tunnel and passes them to the app over a socket pair (AppSocket). The app asks the real
// server and sends the answer back, which is written to the interface as a packet from Address.
//
// One packet on the socket pair is the asking socket (4 bytes IPv4 address, 2 bytes port, network
// order) followed by the DNS message, in both directions.
//
// Nothing sent to Address ever leaves through the tunnel, so a query is never sent unencrypted,
// even when the app does not answer. Tunnels that announce other DNS servers are not affected.
package dnshook

import (
	"encoding/binary"
	"errors"
	"os"
	"sync"
	"sync/atomic"

	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
	"golang.org/x/sys/unix"
)

// Address is the tunnel's own DNS server, 198.18.0.53: from the range reserved for benchmarks
// (RFC 2544), which is not used on the Internet. The app has the same constant (DnsProxy.ADDRESS).
var Address = [4]byte{198, 18, 0, 53}

const (
	clientLen  = 6 // IPv4 address and port in front of every DNS message on the socket pair
	ipLen      = 20
	udpLen     = 8
	tcpLen     = 20
	protoTCP   = 6
	protoUDP   = 17
	dnsPort    = 53
	maxMessage = 8192
	// Room the tun device may need in front of a packet it writes (virtio header).
	headroom = 16
)

// hook is the process's socket pair. Sockets are created once, with the first query or the first
// AppSocket, and stay: queries wait in the socket until the app reads them.
type hook struct {
	once   sync.Once
	engine *os.File
	appFd  int
	err    error
	// The device the last query came from, which gets the answers; nil once it is closed.
	device atomic.Pointer[device]
}

var process hook

// device is a tun.Device without the packets for Address.
type device struct {
	tun.Device
	hook *hook
}

// Wrap returns inner with the packets for Address taken out.
func Wrap(inner tun.Device) tun.Device {
	return &device{Device: inner, hook: &process}
}

// AppSocket returns a new descriptor, owned by the caller, of the app's end of the socket pair.
func AppSocket() (int, error) {
	return process.appSocket()
}

func (h *hook) appSocket() (int, error) {
	if err := h.open(); err != nil {
		return -1, err
	}
	return unix.FcntlInt(uintptr(h.appFd), unix.F_DUPFD_CLOEXEC, 0)
}

func (h *hook) open() error {
	h.once.Do(func() {
		fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM|unix.SOCK_CLOEXEC, 0)
		if err != nil {
			h.err = err
			return
		}
		if err := unix.SetNonblock(fds[0], true); err != nil {
			unix.Close(fds[0])
			unix.Close(fds[1])
			h.err = err
			return
		}
		h.engine = os.NewFile(uintptr(fds[0]), "dnshook")
		h.appFd = fds[1]
		go h.deliver()
	})
	return h.err
}

func (d *device) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	n, err := d.Device.Read(bufs, sizes, offset)
	for i := range n {
		if sizes[i] >= ipLen && d.take(bufs[i][offset:offset+sizes[i]]) {
			sizes[i] = 0 // the engine skips empty packets
		}
	}
	return n, err
}

func (d *device) Close() error {
	d.hook.device.CompareAndSwap(d, nil)
	return d.Device.Close()
}

// take handles packet if it is for Address and reports whether it was.
func (d *device) take(packet []byte) bool {
	if packet[0]>>4 != 4 || [4]byte(packet[16:20]) != Address {
		return false
	}
	headerLen := int(packet[0]&0x0f) * 4
	fragment := binary.BigEndian.Uint16(packet[6:8])&0x3fff != 0
	if headerLen < ipLen || fragment {
		return true
	}
	source := [4]byte(packet[12:16])
	switch payload := packet[min(headerLen, len(packet)):]; packet[9] {
	case protoUDP:
		if len(payload) <= udpLen || binary.BigEndian.Uint16(payload[2:4]) != dnsPort {
			return true
		}
		length := int(binary.BigEndian.Uint16(payload[4:6]))
		if length <= udpLen || length > len(payload) {
			return true
		}
		d.query(source, payload[:2], payload[udpLen:length])
	case protoTCP:
		// There is no TCP service here. Refusing at once is what makes Android's automatic
		// Private DNS (port 853) and a retry over TCP give up without waiting.
		if reset := tcpReset(source, payload); reset != nil {
			_, _ = d.Device.Write([][]byte{reset}, headroom)
		}
	}
	return true
}

// query passes one DNS message to the app. It never waits: if the app does not read, the query is
// lost and the resolver asks again.
func (d *device) query(source [4]byte, port, message []byte) {
	if d.hook.open() != nil {
		return
	}
	d.hook.device.Store(d)
	packet := make([]byte, 0, clientLen+len(message))
	packet = append(packet, source[:]...)
	packet = append(packet, port...)
	packet = append(packet, message...)
	conn, err := d.hook.engine.SyscallConn()
	if err != nil {
		return
	}
	_ = conn.Write(func(fd uintptr) bool {
		_, _ = unix.Write(int(fd), packet)
		return true
	})
}

// deliver writes the app's answers to the interface, for the life of the process.
func (h *hook) deliver() {
	buf := make([]byte, clientLen+maxMessage)
	for {
		n, err := h.engine.Read(buf)
		if err != nil {
			if errors.Is(err, unix.EINTR) {
				continue
			}
			return
		}
		if n <= clientLen {
			continue
		}
		if d := h.device.Load(); d != nil {
			_, _ = d.Device.Write([][]byte{udpAnswer(buf[:n])}, headroom)
		}
	}
}

// udpAnswer builds the packet for one answer of the app, after headroom free bytes.
func udpAnswer(answer []byte) []byte {
	message := answer[clientLen:]
	buf := make([]byte, headroom+ipLen+udpLen+len(message))
	packet := buf[headroom:]
	ipHeader(packet, protoUDP, [4]byte(answer[:4]))
	udp := packet[ipLen:]
	binary.BigEndian.PutUint16(udp[0:2], dnsPort)
	copy(udp[2:4], answer[4:6])
	binary.BigEndian.PutUint16(udp[4:6], uint16(len(udp)))
	copy(udp[udpLen:], message)
	sum := transportChecksum(packet, protoUDP)
	if sum == 0 {
		sum = 0xffff // zero means "no checksum"
	}
	binary.BigEndian.PutUint16(udp[6:8], sum)
	return buf
}

// tcpReset builds the refusal of a connection attempt, or returns nil if segment is not one.
func tcpReset(source [4]byte, segment []byte) []byte {
	const (
		syn = 0x02
		rst = 0x04
		ack = 0x10
	)
	if len(segment) < tcpLen || segment[13]&(syn|rst|ack) != syn {
		return nil
	}
	buf := make([]byte, headroom+ipLen+tcpLen)
	packet := buf[headroom:]
	ipHeader(packet, protoTCP, source)
	tcp := packet[ipLen:]
	copy(tcp[0:2], segment[2:4])
	copy(tcp[2:4], segment[0:2])
	binary.BigEndian.PutUint32(tcp[8:12], binary.BigEndian.Uint32(segment[4:8])+1)
	tcp[12] = tcpLen / 4 << 4
	tcp[13] = rst | ack
	binary.BigEndian.PutUint16(tcp[16:18], transportChecksum(packet, protoTCP))
	return buf
}

// ipHeader fills the IPv4 header of packet, which goes from Address to destination.
func ipHeader(packet []byte, protocol byte, destination [4]byte) {
	packet[0] = 4<<4 | ipLen/4
	binary.BigEndian.PutUint16(packet[2:4], uint16(len(packet)))
	packet[8] = 64
	packet[9] = protocol
	copy(packet[12:16], Address[:])
	copy(packet[16:20], destination[:])
	binary.BigEndian.PutUint16(packet[10:12], ^checksum(0, packet[:ipLen]))
}

// transportChecksum is the UDP or TCP checksum of packet, whose checksum field is still zero.
func transportChecksum(packet []byte, protocol byte) uint16 {
	pseudo := uint32(protocol) + uint32(len(packet)-ipLen)
	pseudo += uint32(checksum(0, packet[12:20]))
	return ^checksum(pseudo, packet[ipLen:])
}

func checksum(sum uint32, data []byte) uint16 {
	for ; len(data) >= 2; data = data[2:] {
		sum += uint32(binary.BigEndian.Uint16(data))
	}
	if len(data) == 1 {
		sum += uint32(data[0]) << 8
	}
	for sum > 0xffff {
		sum = sum>>16 + sum&0xffff
	}
	return uint16(sum)
}
