/* SPDX-License-Identifier: Apache-2.0 */

package dnshook

import (
	"bytes"
	"encoding/binary"
	"os"
	"testing"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
	"golang.org/x/sys/unix"
)

const testOffset = 32

// fakeTun gives the packets in in and collects written ones in out.
type fakeTun struct {
	tun.Device
	in  chan []byte
	out chan []byte
}

func newFake() *fakeTun {
	return &fakeTun{in: make(chan []byte, 8), out: make(chan []byte, 8)}
}

func (f *fakeTun) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	n := 0
	for n < len(bufs) {
		select {
		case p := <-f.in:
			sizes[n] = copy(bufs[n][offset:], p)
			n++
		default:
			if n > 0 {
				return n, nil
			}
			return 0, os.ErrClosed
		}
	}
	return n, nil
}

func (f *fakeTun) Write(bufs [][]byte, offset int) (int, error) {
	for _, b := range bufs {
		f.out <- bytes.Clone(b[offset:])
	}
	return len(bufs), nil
}

func (f *fakeTun) Close() error { return nil }

var client = [4]byte{10, 8, 0, 5}

func packet(destination [4]byte, protocol byte, payload []byte) []byte {
	p := make([]byte, ipLen+len(payload))
	ipHeader(p, protocol, destination)
	copy(p[12:16], client[:])
	copy(p[ipLen:], payload)
	return p
}

func udp(port uint16, message string) []byte {
	p := make([]byte, udpLen+len(message))
	binary.BigEndian.PutUint16(p[0:2], 40000)
	binary.BigEndian.PutUint16(p[2:4], port)
	binary.BigEndian.PutUint16(p[4:6], uint16(len(p)))
	copy(p[udpLen:], message)
	return p
}

func newDevice(t *testing.T) (*device, *fakeTun, *os.File) {
	t.Helper()
	fake := newFake()
	h := &hook{}
	fd, err := h.appSocket()
	if err != nil {
		t.Fatal(err)
	}
	if err := unix.SetNonblock(fd, true); err != nil {
		t.Fatal(err)
	}
	app := os.NewFile(uintptr(fd), "app")
	t.Cleanup(func() {
		app.Close()
		h.engine.Close()
		unix.Close(h.appFd)
	})
	return &device{Device: fake, hook: h}, fake, app
}

func read(t *testing.T, d *device, count int) []int {
	t.Helper()
	bufs := make([][]byte, count)
	for i := range bufs {
		bufs[i] = make([]byte, 2048)
	}
	sizes := make([]int, count)
	n, err := d.Read(bufs, sizes, testOffset)
	if err != nil {
		t.Fatal(err)
	}
	return sizes[:n]
}

func fromApp(t *testing.T, app *os.File) []byte {
	t.Helper()
	buf := make([]byte, 2048)
	if err := app.SetReadDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}
	n, err := app.Read(buf)
	if err != nil {
		t.Fatal(err)
	}
	return buf[:n]
}

func written(t *testing.T, f *fakeTun) []byte {
	t.Helper()
	select {
	case p := <-f.out:
		return p
	case <-time.After(5 * time.Second):
		t.Fatal("nothing was written to the interface")
		return nil
	}
}

func checkSums(t *testing.T, p []byte) {
	t.Helper()
	if checksum(0, p[:ipLen]) != 0xffff {
		t.Error("wrong IP checksum")
	}
	pseudo := uint32(p[9]) + uint32(len(p)-ipLen) + uint32(checksum(0, p[12:20]))
	if checksum(pseudo, p[ipLen:]) != 0xffff {
		t.Error("wrong transport checksum")
	}
}

func TestOnlyPacketsForTheAddressAreTaken(t *testing.T) {
	d, fake, app := newDevice(t)
	fake.in <- packet([4]byte{1, 1, 1, 1}, protoUDP, udp(53, "other server"))
	fake.in <- packet(Address, protoUDP, udp(53, "query"))
	fake.in <- packet(Address, protoUDP, udp(123, "not dns"))
	fake.in <- append([]byte{6 << 4}, make([]byte, 60)...)
	sizes := read(t, d, 4)
	if sizes[0] == 0 || sizes[1] != 0 || sizes[2] != 0 || sizes[3] == 0 {
		t.Fatalf("sizes %v", sizes)
	}
	want := append([]byte{10, 8, 0, 5, 0x9c, 0x40}, "query"...)
	if got := fromApp(t, app); !bytes.Equal(got, want) {
		t.Fatalf("app got %q", got)
	}
}

func TestAnswersGoBackToTheAskingSocket(t *testing.T) {
	d, fake, app := newDevice(t)
	for _, answer := range []string{"answer", "odd lengths", string(make([]byte, 4096))} {
		fake.in <- packet(Address, protoUDP, udp(53, "query"))
		read(t, d, 1)
		header := fromApp(t, app)[:clientLen]
		if _, err := app.Write(append(bytes.Clone(header), answer...)); err != nil {
			t.Fatal(err)
		}
		p := written(t, fake)
		checkSums(t, p)
		if [4]byte(p[12:16]) != Address || [4]byte(p[16:20]) != client || p[9] != protoUDP {
			t.Fatalf("wrong IP header % x", p[:ipLen])
		}
		if binary.BigEndian.Uint16(p[20:22]) != 53 || binary.BigEndian.Uint16(p[22:24]) != 40000 {
			t.Fatalf("wrong ports % x", p[20:24])
		}
		if string(p[ipLen+udpLen:]) != answer {
			t.Fatal("wrong answer")
		}
	}
}

func TestTCPIsRefusedAtOnce(t *testing.T) {
	d, fake, _ := newDevice(t)
	segment := make([]byte, tcpLen)
	binary.BigEndian.PutUint16(segment[0:2], 40001)
	binary.BigEndian.PutUint16(segment[2:4], 853)
	binary.BigEndian.PutUint32(segment[4:8], 7)
	segment[13] = 0x02
	fake.in <- packet(Address, protoTCP, segment)
	if sizes := read(t, d, 1); sizes[0] != 0 {
		t.Fatal("sent through the tunnel")
	}
	p := written(t, fake)
	checkSums(t, p)
	tcp := p[ipLen:]
	if binary.BigEndian.Uint16(tcp[0:2]) != 853 || binary.BigEndian.Uint16(tcp[2:4]) != 40001 ||
		binary.BigEndian.Uint32(tcp[8:12]) != 8 || tcp[13] != 0x14 {
		t.Fatalf("not a reset: % x", tcp)
	}
	// Never an answer to a reset.
	segment[13] = 0x04
	fake.in <- packet(Address, protoTCP, segment)
	read(t, d, 1)
	if len(fake.out) != 0 {
		t.Fatal("answered a reset")
	}
}

func TestDamagedPacketsAreDropped(t *testing.T) {
	d, fake, app := newDevice(t)
	short := packet(Address, protoUDP, udp(53, "query"))[:ipLen+4]
	badHeader := packet(Address, protoUDP, udp(53, "query"))
	badHeader[0] = 4<<4 | 15
	badHeader = badHeader[:ipLen+udpLen]
	tooLong := packet(Address, protoUDP, udp(53, "query"))
	binary.BigEndian.PutUint16(tooLong[ipLen+4:], 2000)
	fragment := packet(Address, protoUDP, udp(53, "query"))
	fragment[6] = 0x20
	tiny := packet(Address, protoTCP, []byte{1})
	for _, p := range [][]byte{short, badHeader, tooLong, fragment, tiny, packet(Address, 1, nil)} {
		fake.in <- p
		if sizes := read(t, d, 1); sizes[0] != 0 {
			t.Fatalf("sent through the tunnel: % x", p)
		}
	}
	fake.in <- packet(Address, protoUDP, udp(53, "good"))
	read(t, d, 1)
	if got := fromApp(t, app); string(got[clientLen:]) != "good" {
		t.Fatalf("app got %q", got)
	}
}

func TestAnAnswerAfterTheTunnelClosedIsDropped(t *testing.T) {
	d, fake, app := newDevice(t)
	fake.in <- packet(Address, protoUDP, udp(53, "query"))
	read(t, d, 1)
	question := fromApp(t, app)
	if err := d.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := app.Write(question); err != nil {
		t.Fatal(err)
	}
	// The next tunnel gets its answer; the closed one is never written to.
	fake2 := newFake()
	next := &device{Device: fake2, hook: d.hook}
	fake2.in <- packet(Address, protoUDP, udp(53, "next"))
	read(t, next, 1)
	if _, err := app.Write(fromApp(t, app)); err != nil {
		t.Fatal(err)
	}
	for string(written(t, fake2)[ipLen+udpLen:]) != "next" {
		// The late answer may arrive first; the resolver ignores it.
	}
	if len(fake.out) != 0 {
		t.Fatal("wrote to a closed tunnel")
	}
}

func TestAnAppThatDoesNotReadNeverBlocksTheTunnel(t *testing.T) {
	d, fake, _ := newDevice(t)
	done := make(chan struct{})
	go func() {
		defer close(done)
		for range 5000 {
			fake.in <- packet(Address, protoUDP, udp(53, "query"))
			bufs, sizes := [][]byte{make([]byte, 2048)}, make([]int, 1)
			_, _ = d.Read(bufs, sizes, testOffset)
		}
	}()
	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("blocked")
	}
}
