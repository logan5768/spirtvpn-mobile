package main

import (
	"context"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net"
	"os"
	"os/signal"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	golog "github.com/gologme/log"
	"github.com/things-go/go-socks5"
	"github.com/yggdrasil-network/yggdrasil-go/src/config"
	"github.com/yggdrasil-network/yggdrasil-go/src/core"

	yggnetstack "ygg-proxy/netstack"
)

type ProxyConfig struct {
	Peers      []string `json:"peers"`
	RemoteAddr string   `json:"remote_addr"`
	ListenAddr string   `json:"listen_addr"`
	PrivateKey string   `json:"private_key"`
}

// Fallback peers — used if config peers are dead
var fallbackPeers = []string{
	"tcp://46.151.26.108:60575",
	"tcp://188.225.9.167:18226",
	"tls://ru2.cert.dev:7041",
	"tls://45.95.202.21:443",
	"tls://188.225.9.167:18227",
	"tls://ygg-msk-1.averyan.ru:8362",
	"tcp://ygg-msk-1.averyan.ru:8363",
	"tcp://ip4.01.msk.ru.dioni.su:9002",
	"tls://ip4.01.msk.ru.dioni.su:9003",
	"tcp://ekb.itrus.su:7991",
	"tls://ekb.itrus.su:7992",
	"tls://kursk.cleverfox.org:15015",
	"tcp://box.paulll.cc:13337",
	"tls://box.paulll.cc:13338",
	"tls://yggno.de:18227",
}

func p(format string, args ...interface{}) {
	fmt.Fprintf(os.Stdout, format+"\n", args...)
}

// selectPeers: TCP-dials all candidates, returns top 3 by latency
func selectPeers(candidates []string) []string {
	p("peer select: testing %d candidates...", len(candidates))

	type result struct {
		uri     string
		latency time.Duration
		ok      bool
	}

	results := make([]result, len(candidates))
	var wg sync.WaitGroup
	for i, uri := range candidates {
		wg.Add(1)
		go func(idx int, peerURI string) {
			defer wg.Done()
			hp := peerURI
			if j := strings.Index(hp, "://"); j >= 0 {
				hp = hp[j+3:]
			}
			start := time.Now()
			conn, err := net.DialTimeout("tcp", hp, 3*time.Second)
			lat := time.Since(start)
			if err != nil {
				results[idx] = result{uri: peerURI, ok: false}
				return
			}
			conn.Close()
			results[idx] = result{uri: peerURI, latency: lat, ok: true}
		}(i, uri)
	}
	wg.Wait()

	var good []result
	for _, r := range results {
		if r.ok {
			good = append(good, r)
			p("  OK %4dms %s", r.latency.Milliseconds(), r.uri)
		}
	}
	sort.Slice(good, func(i, j int) bool { return good[i].latency < good[j].latency })

	n := 3
	if len(good) < n {
		n = len(good)
	}
	out := make([]string, n)
	for i := 0; i < n; i++ {
		out[i] = good[i].uri
	}
	p("peer select: %d/%d online, using top %d", len(good), len(candidates), n)
	return out
}

// dnsTCPConn wraps a net.Conn to add/strip the 2-byte length prefix
// required by DNS-over-TCP (RFC 1035 §4.2.2).
// tun2socks sends raw DNS messages (no prefix) over SOCKS5 CONNECT,
// but DNS servers expect the TCP framing.
type dnsTCPConn struct {
	net.Conn
}

func (c *dnsTCPConn) Write(p []byte) (int, error) {
	buf := make([]byte, 2+len(p))
	binary.BigEndian.PutUint16(buf, uint16(len(p)))
	copy(buf[2:], p)
	_, err := c.Conn.Write(buf)
	if err != nil {
		return 0, err
	}
	return len(p), nil
}

func (c *dnsTCPConn) Read(p []byte) (int, error) {
	var lenBuf [2]byte
	if _, err := io.ReadFull(c.Conn, lenBuf[:]); err != nil {
		return 0, err
	}
	msgLen := binary.BigEndian.Uint16(lenBuf[:])
	if int(msgLen) > len(p) {
		return 0, fmt.Errorf("dns response too large: %d > %d", msgLen, len(p))
	}
	return io.ReadFull(c.Conn, p[:msgLen])
}

// socks5Handshake performs SOCKS5 CONNECT handshake with a remote proxy.
// After this returns nil, conn is ready for tunneled data.
func socks5Handshake(conn net.Conn, target string) error {
	host, portStr, err := net.SplitHostPort(target)
	if err != nil {
		return fmt.Errorf("split host/port: %w", err)
	}
	port, _ := strconv.Atoi(portStr)

	// 1. Greeting: VER=5, NMETHODS=1, METHOD=0 (no auth)
	if _, err := conn.Write([]byte{0x05, 0x01, 0x00}); err != nil {
		return fmt.Errorf("write greeting: %w", err)
	}

	// 2. Server auth choice
	buf := make([]byte, 2)
	if _, err := io.ReadFull(conn, buf); err != nil {
		return fmt.Errorf("read auth: %w", err)
	}
	if buf[0] != 0x05 || buf[1] != 0x00 {
		return fmt.Errorf("auth rejected: %x", buf)
	}

	// 3. CONNECT request
	// VER=5, CMD=1(CONNECT), RSV=0, ATYP=3(domain), LEN, HOST, PORT
	req := make([]byte, 0, 7+len(host))
	req = append(req, 0x05, 0x01, 0x00, 0x03, byte(len(host)))
	req = append(req, []byte(host)...)
	req = append(req, byte(port>>8), byte(port&0xff))
	if _, err := conn.Write(req); err != nil {
		return fmt.Errorf("write connect: %w", err)
	}

	// 4. Response: VER + REP + RSV + ATYP
	resp := make([]byte, 4)
	if _, err := io.ReadFull(conn, resp); err != nil {
		return fmt.Errorf("read response: %w", err)
	}
	if resp[1] != 0x00 {
		return fmt.Errorf("connect refused: rep=%d", resp[1])
	}

	// 5. Skip bind address (varies by ATYP)
	switch resp[3] {
	case 0x01: // IPv4 (4 bytes) + port (2 bytes)
		_, _ = io.ReadFull(conn, make([]byte, 6))
	case 0x04: // IPv6 (16 bytes) + port (2 bytes)
		_, _ = io.ReadFull(conn, make([]byte, 18))
	case 0x03: // Domain: 1 byte len + domain + port (2 bytes)
		lb := make([]byte, 1)
		_, _ = io.ReadFull(conn, lb)
		_, _ = io.ReadFull(conn, make([]byte, int(lb[0])+2))
	}

	return nil
}

func main() {
	cfgFile := flag.String("config", "", "path to JSON config")
	flag.Parse()
	if *cfgFile == "" {
		p("FATAL: usage: ygg-proxy -config <config.json>")
		os.Exit(1)
	}

	data, err := os.ReadFile(*cfgFile)
	if err != nil {
		p("FATAL: read config: %v", err)
		os.Exit(1)
	}
	var cfg ProxyConfig
	if err := json.Unmarshal(data, &cfg); err != nil {
		p("FATAL: parse config: %v", err)
		os.Exit(1)
	}
	if cfg.ListenAddr == "" {
		cfg.ListenAddr = "127.0.0.1:10800"
	}

	// Merge config peers + fallback, deduplicate
	seen := map[string]bool{}
	var allPeers []string
	for _, peer := range cfg.Peers {
		if !seen[peer] {
			allPeers = append(allPeers, peer)
			seen[peer] = true
		}
	}
	for _, peer := range fallbackPeers {
		if !seen[peer] {
			allPeers = append(allPeers, peer)
			seen[peer] = true
		}
	}

	// Select best peers by TCP latency
	bestPeers := selectPeers(allPeers)
	if len(bestPeers) == 0 {
		p("FATAL: no reachable peers")
		os.Exit(1)
	}

	p("starting: %d peers, remote=%s, listen=%s", len(bestPeers), cfg.RemoteAddr, cfg.ListenAddr)
	for _, peer := range bestPeers {
		p("  peer: %s", peer)
	}

	// ---- Yggdrasil config ----
	yggCfg := config.GenerateConfig()
	yggCfg.Peers = bestPeers
	yggCfg.IfName = "none"
	yggCfg.AdminListen = "none"
	yggCfg.Listen = []string{}

	// Private key persistence
	keyFile := *cfgFile + ".key"
	if cfg.PrivateKey != "" {
		kb, _ := hex.DecodeString(cfg.PrivateKey)
		yggCfg.PrivateKey = config.KeyBytes(kb)
	} else if savedKey, err := os.ReadFile(keyFile); err == nil {
		kb, err := hex.DecodeString(strings.TrimSpace(string(savedKey)))
		if err == nil {
			yggCfg.PrivateKey = config.KeyBytes(kb)
			p("loaded key from %s", keyFile)
		}
	}
	os.WriteFile(keyFile, []byte(hex.EncodeToString(yggCfg.PrivateKey[:])), 0600)

	if err := yggCfg.GenerateSelfSignedCertificate(); err != nil {
		p("FATAL: cert: %v", err)
		os.Exit(1)
	}

	// ---- Start Yggdrasil ----
	logger := golog.New(os.Stderr, "[ygg] ", golog.LstdFlags)
	logger.EnableLevel("error")
	logger.EnableLevel("warn")

	var opts []core.SetupOption
	for _, peer := range bestPeers {
		opts = append(opts, core.Peer{URI: peer})
	}

	node, err := core.New(yggCfg.Certificate, logger, opts...)
	if err != nil {
		p("FATAL: ygg start: %v", err)
		os.Exit(1)
	}
	defer node.Stop()

	localAddr := node.Address()
	p("ygg addr: %s", localAddr)

	// ---- Yggstack netstack ----
	s, err := yggnetstack.CreateYggdrasilNetstack(node)
	if err != nil {
		p("FATAL: netstack: %v", err)
		os.Exit(1)
	}

	// ---- Wait for peers ----
	p("waiting for peers...")
	for i := 0; i < 20; i++ {
		time.Sleep(1 * time.Second)
		peers := node.GetPeers()
		up := 0
		for _, pr := range peers {
			if pr.Up {
				up++
			}
		}
		p("  t+%ds: %d/%d peers up", i+1, up, len(peers))
		if up >= 1 && i >= 5 {
			break
		}
	}

	for _, pr := range node.GetPeers() {
		st := "DOWN"
		if pr.Up {
			st = "UP"
		}
		p("  [%s] %s lat=%v", st, pr.URI, pr.Latency)
	}

	// ---- Connectivity test ----
	for i := 1; i <= 5; i++ {
		start := time.Now()
		tctx, tcancel := context.WithTimeout(context.Background(), 10*time.Second)
		tc, err := s.DialContext(tctx, "tcp", cfg.RemoteAddr)
		tcancel()
		if err != nil {
			p("MESH [%d/5] FAIL %v (%v)", i, err, time.Since(start).Round(time.Millisecond))
		} else {
			p("MESH [%d/5] OK %v", i, time.Since(start).Round(time.Millisecond))
			tc.Close()
		}
	}

	// ---- SOCKS5 server with chain to 3proxy via mesh ----
	// TCP CONNECT: dial 3proxy through mesh → SOCKS5 chain → target
	// UDP ASSOCIATE: handled by go-socks5 locally (DNS goes via real network,
	//   since our app is excluded from VPN via addDisallowedApplication)
	remoteAddr := cfg.RemoteAddr

	chainDialer := func(ctx context.Context, network, addr string) (net.Conn, error) {
		start := time.Now()

		// All traffic goes through mesh → 3proxy
		meshConn, err := s.DialContext(ctx, "tcp", remoteAddr)
		if err != nil {
			p("CHAIN FAIL mesh %s: %v (%v)", addr, err, time.Since(start).Round(time.Millisecond))
			return nil, fmt.Errorf("mesh dial: %w", err)
		}

		if err := socks5Handshake(meshConn, addr); err != nil {
			meshConn.Close()
			p("CHAIN FAIL socks5 %s: %v (%v)", addr, err, time.Since(start).Round(time.Millisecond))
			return nil, fmt.Errorf("socks5 chain: %w", err)
		}

		p("CHAIN OK %s (%v)", addr, time.Since(start).Round(time.Millisecond))

		// DNS (port 53): wrap with TCP DNS framing (2-byte length prefix)
		_, portStr, _ := net.SplitHostPort(addr)
		if portStr == "53" {
			return &dnsTCPConn{meshConn}, nil
		}
		return meshConn, nil
	}

	server := socks5.NewServer(
		socks5.WithDial(chainDialer),
	)

	p("READY: SOCKS5 %s -> chain via %s", cfg.ListenAddr, cfg.RemoteAddr)

	// Signal handling
	go func() {
		ch := make(chan os.Signal, 1)
		signal.Notify(ch, syscall.SIGTERM, syscall.SIGINT)
		<-ch
		p("shutting down")
		os.Exit(0)
	}()

	if err := server.ListenAndServe("tcp", cfg.ListenAddr); err != nil {
		p("FATAL: socks5 server: %v", err)
		os.Exit(1)
	}
}
