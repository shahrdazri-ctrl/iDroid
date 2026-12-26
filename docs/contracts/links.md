# Contract: host links (L3)

How the guest's device reaches the host: the screen, sound, input, sensors, battery,
radios. A host backend (L4) is any program that speaks these links. Overview:
[../layers.md](../layers.md).

`ikernel` describes hardware to iOS and ends each device at a socket. What is behind the
socket is the host's business: an Android service, a window on a desktop, a browser page,
or nothing.

## Today

### The links

The byte layout of every record is specified in the header named in the last column. Those
headers are the normative text; this table is the index. All integers are little-endian.

| Link | `ikernel` argument | Listens | Carries | Specified in |
| --- | --- | --- | --- | --- |
| Panel | `--panel-socket PATH`, `--panel-port N` | `ikernel` (the process that owns the framebuffer, `backboardd`) | out: frames, panel power and refresh rate, sensor rates, cursor, colour matrix, keyboard and controller feedback. in: touch, buttons, keyboard, mouse, stylus, controllers, sensor samples | `kernel/hostlink.h` |
| Audio | `--audio-socket PATH`, or the TCP port after the panel's | `ikernel` (the process that opens `/dev/idroid-audio`, `audiomxd`) | out: a 16-byte format record, then PCM while there is sound | `kernel/hostlink.h` |
| Volume | a socket beside the root | `ikernel` | both directions, 8 bytes per step. `IDVL` carries a little-endian float from 0 to 1. `IDVR` is a replay to Android on reconnect | `kernel/hostlink.h` |
| Battery | `--battery-socket PATH` | `ikernel` (the first process) | in: battery readings (`IDBT`), location fixes (`IDLC`), SIM state (`IDCL`) | `kernel/hostlink.h`, `battery.h`, `sensors.h`, `cellular.h` |
| Torch | `--torch-socket PATH` | `ikernel` (the first process) | in: status. out: requests | `kernel/hostlink.h`, `torch.h` |
| Wi-Fi | `--wifi-socket PATH` | `ikernel` (the first process) | in: state and scan tables. out: scan requests and other commands | `kernel/wifi.h` |
| Bluetooth | `--bluetooth-socket PATH` | see [architecture.md](../architecture.md#bluetooth-discovery-pairing-and-gatt) | discovery, pairing, GATT, audio | `kernel/bluetooth.h`, `bluetooth_audio.h` |
| GPU | `--gpu SOCKET` | the GPU host | the Metal driver's calls, memory grants, swaps | `kernel/gpu_link.h`, [gpu.md](gpu.md) |
| Display | none (abstract socket `idroid-display`) | the host backend | GPU frames as buffer handles, with fences and timing | `kernel/display_link.h`, [gpu.md](gpu.md) |

### Panel limits on S23 Lab

The 20-byte `IDNP` request carries four little-endian words after the tag.
They select omission of GPU pictures, suppression of boosts, a temporary
frame ceiling in Hz (30, 60, or 0 for none), and a reserved zero. Each
connection controls its own touch boosts. A display client that omits GPU
pictures and opts into cursor or colour updates also controls cold app launch
boosts and frame pacing. It can send `IDNP` before the opt-in. The lowest
active ceiling wins across reconnects. Removing the last limit restores the
boot rate. A health probe or a companion sending only `IDNP` cannot change
this shared budget.

### S23 Lab network snapshots

The optional `network-v6` file beside the root contains one 44-byte `IXN6` record per
routed IPv6 source. This fork uses the private range in L11. The host replaces the
file atomically and removes it when it has no such addresses. See
`kernel/network_route.h` and `NetworkLink.java`. Older hosts and guests can omit it.

| Offset | Size | Meaning |
| --- | --- | --- |
| 0 | 4 | `IXN6` |
| 4 | 16 | Source address in network byte order |
| 20 | 4 | Little-endian prefix length from 0 through 128 |
| 24 | 16 | Next hop in network byte order, all zero for a direct link |
| 40 | 4 | Little-endian flags and host interface index |

Flags follow the existing `network-v4` bit assignments. Bit 0 denotes a default route,
bit 1 Wi-Fi, bit 2 known transport, bit 3 cellular, bit 4 Ethernet, bit 5 known cost,
bit 6 metered and bit 7 an IPv6 route. Bits 8 through 31 hold the host index.
`network-v4` keeps its original 16-byte format of four network-order words for address,
mask, gateway and flags. A host can publish both files for a dual-stack link.

On a change of the primary Android network, the panel atomically replaces
the optional eight-byte `network-path` file after publishing the routes.
It contains `IXNH` and a nonzero little-endian 32-bit generation. The value
starts from a random seed and carries no Android network identity. A new
generation lets listeners recheck an otherwise identical live path, even
when they missed the gap between two Wi-Fi leases. It cannot supply a
route, enable a resolver or override the publisher lock. Hosts without
this file still report changes to route and DNS data.

The kernel accepts only a complete IPv6 record with bits 0 and 7 set while the
publisher holds `network-dns.lock` and a host IPv6 socket selects the same source.
When both families are published, en0 advertises both addresses only for matching
host indices, transports and cost. Each family has its own default route. A
translated IPv4 source in 192.0.0.0/29 with an empty IPv4 snapshot can use the
IPv6 parent's transport and cost. Its IPv4 mask and gateway still come from the
live host. An old snapshot cannot authorize reading a previous network's DNS
servers. One store update publishes the active families, withdraws obsolete ones
and updates DNS.

The optional `network-dns` file lists up to four servers per family, one address
per line. The NECP DNSAgent publishes unscoped servers from each verified
address family. If the list is empty, as with active Private DNS, it points
only to the guest's loopback relay to the host resolver. An IPv6-only configd
service also uses the local relay so the host can perform DNS64. A scoped
host address is never copied into the guest's DNSAgent configuration.

### S23 Lab account and store shortcuts

The phone panel writes one complete action to `quick-actions.fifo` after
the Home Screen is ready. The installer reads `/dev/idroid-quick-actions`.
The following commands only request navigation. The iOS apps handle all
sign-in, setup, authorization and installation prompts.

| Byte | Destination |
| --- | --- |
| `P` | Apple Account in Settings, falling back to Settings |
| `I` | App Store |
| `M` | The account page in the App Store |
| `T` | TestFlight or, when absent, its App Store listing |
| `U` | Account creation on account.apple.com |
| `H` | Account management on account.apple.com |
| `O` | iCloud.com |

The Android panel accepts text shares and browser VIEW intents for HTTPS
product links on apps.apple.com and invitations on testflight.apple.com.
It strips queries and fragments. The exported activity passes a one-use
reference, valid in that process for two minutes, to the review dialog.
While waiting for the Home Screen, a newer share replaces the pending
one. Cancelling the wait discards its reference. If the wait exceeds
two minutes, the review dialog asks for a new link. No link is opened
until the user reviews and accepts it.
Browser links mixed with streams or unrelated clip items are rejected.
A text share may start with a single page title, including Apple's
leading text-direction mark. The title is discarded. Only the second
line is parsed as a URL. A browser VIEW or a pasted URL must stand alone.

The Android catalog also uses the product command below. After an
explicit search or chart selection it checks the software kind, numeric
product ID and apps.apple.com link against one another. The panel
reconstructs the listing URL with the selected region for review. Only
**Open in iOS** sends the product ID, once the Home Screen is ready.
There are no search strings, charts, regions or issuer-provided URLs
on the FIFO.

After user review, a product link sends `[s` followed by 1–12 decimal
digits with no leading zero and `]`. A TestFlight invitation sends `[t`
followed by the 16 lowercase hexadecimal digits of an eight-character
ASCII alphanumeric code and `]`. Use a single atomic write for each
frame. The reader can receive partial or multiple frames and constructs
the destination with a fixed scheme and host. Never log these messages.

### S23 Lab service diagnostics

An explicit `Y` on the guest quick-actions FIFO requests an Apple service
check. The panel first shows the destinations and creates a new private
`network-check.report` file. The iPhone helper opens it once through
`/dev/idroid-network-report`. Its fixed 23-byte reply uses the private
`IXAC` magic and one ASCII status per stage. No account identifier, token,
URL parameter, response body or address is returned.

| Offset | Length | Field |
| --- | --- | --- |
| 0 | 4 | `IXAC` |
| 4 | 3 | AuthenticationServicesAgent, App Store registration, TestFlight registration |
| 7 | 5 | Account, App Store, TestFlight and iCloud HTTPS, public US TestFlight metadata |
| 12 | 4 | NWPath status, IPv4, IPv6, DNS |
| 16 | 3 | Default route, account and store reachability |
| 19 | 4 | TLS connections to account.apple.com, appleid.cdn-apple.com, idmsa.apple.com and gsa.apple.com |

`+` means the individual operation succeeded, `-` means unavailable and
`?` means unknown. Other codes are `D` for DNS failure, `S` for TLS failure,
`T` for timeout, `N` for offline, `H` for HTTP error, `R` for redirect and
`C` for a required connection. A busy helper returns just `B`. Legacy `K`
still requests the 16-byte `V` record with bytes 4 through 18 above, without
the additional TLS probes. Diagnostic requests never submit an account or
complete a sign-in.

### What holds for every link

- **L1. A link is optional.** `ikernel` boots with none. A link that is not given means the
  device behind it is absent or idle: no battery link, no battery readings; no GPU link, the
  CPU renderer and the panel link's copied frames.
- **L2. `ikernel` does not know which host it has.** No record names Android. Where a field
  is defined by an Android API today (the battery record's `BatteryManager` status, a fix's
  `CLOCK_BOOTTIME` time), that definition is the field's meaning for every host, and a
  host on another system translates to it.
- **L3. Records begin with a four-character magic** (`'IDxx'`, a little-endian `u32`).
  Framing is by fixed record size per magic, or one record a packet on `SOCK_SEQPACKET`.
- **L4. Units are the guest's.** Coordinates are 0..1 across the panel with the origin top
  left; sensor axes and units are iOS's (`kernel/hostlink.h`, `IDSN`). The host converts.
- **L5. Time is `CLOCK_MONOTONIC` nanoseconds of the substrate.** A host on another clock
  asks for a clock sample (`IDTS` on the panel link) and converts. This matters across a
  virtual machine boundary, where the host's clock is not the substrate's.
- **L6. Access.** A Unix socket link accepts only clients of `ikernel`'s own user
  (`SO_PEERCRED`). TCP on loopback is for development only: any program on the machine can
  read the screen and touch it. A product backend passes `--panel-port 0`.
- **L7. Reconnection.** A client may disconnect and connect again at any time. The server
  resends current state on connect (the rates of the sensors that are on, the latest colour
  matrix to a client that opted in).
  A client that falls behind loses whole frames or whole audio cycles, never part of one.
- **L8. Several clients** may hold the panel link at once. A touch belongs to the
  connection that began it until the finger lifts or the connection ends.

### What differs between links today

These are facts about the present, and the reason for the planned work below.

- **Versioning is per link and by different means.** The display link has a version word
  (`IDSH`). The GPU link tells an older host by the error it answers and asks again in the
  older form (`ask_swap`, `read_shown`). The panel link uses opt-in records (`IDCU`,
  `IDCO`, `IDNP`). The battery link has none.
- **An unknown record is handled differently.** On the panel link both ends pass over it
  (L10). On the battery link `ikernel` ends the connection; on the display link an older
  host ignores the packet.
- **Magics are unique per link, not across links.** `IDTS` is a clock sample on the panel
  link and a status record on the torch link; `IDPT` is a pointer event on the panel link
  and an on-glass time on the display link.
- **Numbers have already diverged between `main` and a fork.** Since
  [carryseed](https://github.com/everettjf/carryseed) branched, both sides added to the same
  number spaces. GPU link operations 15, 16 and 17 are `kSwap`, `kShown` and `kFrameThread`
  on `main` and the VideoToolbox messages there. Panel sensors 6, 7 and 8 are ambient light,
  compass motion and location on `main`, and heading, north-referenced motion and a hinge
  angle there. A host of one cannot be used with an `ikernel` of the other.
- For `kFrameThread`, input 0 is the calling process's host thread ID. The
  optional second scalar identifies an app thread (0), compositor (1) or
  cold foreground app launch (2). Earlier hosts that only test for 1 handle
  a cold start as an ordinary app thread. The request size stays the same.
- **One argument per link**, each with its own name.
- **Some links pass file descriptors** (`SCM_RIGHTS`): the GPU link's memory region and
  surface RAM, the display link's buffer handles and fences. These cannot cross a virtual
  machine or a browser boundary as they are.
- **The battery link carries three unrelated things** (battery, location, cellular).

### Unknown records

- **L10. On the panel link, a record a peer does not know is passed over** and the
  connection stays: 20 bytes from a client, a 16-byte header from `ikernel`
  (`link_magic` in `kernel/panel_reader.h`, `PanelLink.java`, `CompanionRemote.java`,
  `tools/panel.py`). It is
  taken for a record where its magic is a link's: `I`, then three of `A`-`Z` and `0`-`9`.
  Bytes that are no record end the connection, and so does a known record that is
  malformed (a frame of a size that is none), since its payload may follow. Two rules follow for new records: one from
  a client is 20 bytes, and one from `ikernel` with a payload after its header is sent only
  to a client that asked for it.
- **A peer from before this ends the connection on an unknown record**, in both
  directions. A record that such a peer must not see is therefore sent only once the peer
  has shown it is newer. This is what a hello (L9) has to work around.

### The registry of numbers

- **L11. Numbers are allocated in [numbers.toml](numbers.toml)** before a source file uses
  them: record magics, GPU link operations (`kernel/gpu_link.h`, `enum Op`) and panel sensor
  numbers (`kernel/hostlink.h`, `enum Sensor`). `tests/host/test_link_numbers.py` checks the
  sources against it in CI: a number the registry lacks, a number given twice, or a magic
  whose value is not its four characters fails.
- **A new magic is unique across all links.** The three that are shared today (`IDTS`,
  `IDPT`, `IDTM`) are listed as legacy and no more are added.
- **Each space has a private range** for forks and experiments, which the registry never
  allocates from: magics that begin with `IX` (shared ones begin with `ID`), GPU link
  operations `0x1000` to `0x1fff`, sensor numbers 128 to 255. A private number moves into
  the shared range when its record is accepted here.

### Checks that exist

`tests/host`: `test_panel_*.py`, `panelreadtest.cpp`, `audiolinktest.cpp`,
`batterytest.cpp`, `test_location_link.py`, `test_wifi_link.py`, `wifitest.cpp`,
`torchtest.cpp`, `TorchLinkTest.java`, `PanelOutputTest.java`, `PanelOutboxTest.java`.
`tools/panel.py` is a complete client of the panel and audio links and serves as the
reference host for them.

## Planned

Compatibility rule for all of it: a host or an `ikernel` that predates a change keeps
working with one that has it. New behaviour is negotiated, never assumed.

- **L9. Hello.** A record from the client, first on the connection: a protocol version
  and a word of capability bits. `ikernel` answers with its own, and only to a client that
  sent one, so a client that sends none sees today's behaviour. A server from before L10
  ends the connection on the hello; the client then connects again without it and treats
  the server as version 0, as the GPU link asks an older host again in the older form. A
  server with L10 but no hello passes over it and says nothing, so a client does not wait
  for the answer: the server is version 0 until its hello arrives.
  Capabilities replace the opt-in records and the ask-again probes over time.
- **L10 on the other links.** The battery, torch and Wi-Fi links skip unknown records as
  the panel link does. New records carry their length, so that one with a payload can be
  passed over too.
- **Generated constants.** The C++, Java, JavaScript and Python constants are generated
  from the registry (L11), in place of being written by hand and checked against it. The
  registry also takes capability bits (L9) and record lengths (L10) as those arrive.
- **L12. One argument.** `--link NAME=TRANSPORT:ADDRESS`, for example
  `--link panel=unix:/path/panel.sock` or `--link battery=tcp:127.0.0.1:27050`. The
  existing arguments stay as aliases. The address forms follow the ones carryseed already
  uses for its GPU link: `tcp:HOST:PORT` and `vsock:CID:PORT`.
- **L13. Transport independence.** A link is defined over an ordered, reliable byte
  stream or packet sequence. Transports: Unix socket, TCP, vsock (for a microVM), and
  whatever a WebAssembly substrate offers as a socket. Nothing in a record depends on the
  transport.
- **L14. File descriptor passing is a capability.** Where the transport cannot pass
  descriptors, the peers fall back to a form that needs none: copied frames on the panel
  link in place of buffer handles on the display link. Zero-copy across a boundary is the
  GPU pipeline's question ([gpu.md](gpu.md)).
- **L15. Location and cellular get links of their own**, leaving the battery link to the
  battery. The old combined form stays accepted.
- **L16. A reference host and a conformance suite.** A headless program that serves or
  connects every link and checks a peer against this contract, clause by clause. A new
  backend is ready for review when it passes.

## Writing a new host backend

The least a backend must do to show iOS and take touches:

1. Start `ikernel` with a panel link, by socket or TCP.
2. Connect, read `IDFB` frames and `IDPW` power records, and draw them.
3. Send `IDTC` touches and `IDKY` buttons, with `IDTM` times if input arrives in batches.

Everything else is optional and additive: audio, sensors as `IDSR` asks for them, battery,
controllers, hardware rendering. `tools/panel.py` does the first three steps in a few
hundred lines and is the place to start reading.
