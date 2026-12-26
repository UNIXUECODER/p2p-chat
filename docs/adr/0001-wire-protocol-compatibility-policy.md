# ADR 0001: Wire protocol compatibility policy

> pre-m6h-hardening-plan.md finding B-3. First entry in `docs/adr/` — no ADR convention existed
> in this project before this; establishing `docs/adr/000N-title.md` as the pattern for future
> ones, numbered sequentially, one decision per file.

## Status

Accepted and implemented.

## Context

B-1 gave every hand-rolled codec a version byte. That closes "can a decoder tell corrupt from
too-new" but doesn't answer the actual policy question underneath it: when a node receives
something it doesn't fully understand — a message type it's never heard of, a field it doesn't
recognize, a protocol version newer than its own — what should it *do*? Without a written answer,
that question gets re-litigated separately for each of the four codecs, and for the router that
dispatches between them, with no guarantee the answers agree with each other. `GROUP_OP` and
`PRESENCE_PING` (reserved marker values 5 and 9, no codec yet) are the concrete near-term case:
M8 or a presence feature will eventually make these real, and a node running *before* that
milestone will keep receiving them from any peer running *after* it, for as long as this network
has nodes on different versions running at once — which, for a P2P system with no forced update
mechanism, is indefinitely.

## Decision

Three categories, three different responses, matching the audit's own framing exactly:

1. **Unknown message type** — a marker byte the receiving code has never heard of at all, or one
   it recognizes as reserved-for-later (`GROUP_OP`, `PRESENCE_PING`) but doesn't implement yet.
   **Response: ignore and log.** This is not an error. A node running behind a peer on protocol
   features is an expected, permanent steady state for this kind of network, not an exceptional
   one — treating it as an exception (throwing, tearing down state, surfacing it as a failure)
   punishes exactly the interoperability this policy exists to protect.

2. **Unknown field within an otherwise-recognized message** — a message type this build does
   understand, carrying additional data this build's version of that message's format doesn't
   define. **Response: ignore.** Decode what's recognized, discard what isn't, don't fail the
   whole message over it.

3. **A protocol version newer than this build supports** — the version byte itself (B-1) doesn't
   match. **Response: refuse, distinguishably.** Not silently drop, not attempt a best-effort
   partial decode of a format that might have changed shape entirely — refuse clearly, with an
   error a caller can tell apart from "this data is corrupt" (`UnsupportedProtocolVersionException`,
   B-1). "Refuse with a clear user-facing error" is the audit's own phrasing; the user-facing part
   is M7's job once a UI exists to phrase it in — what this project can do today is make sure the
   *daemon-level* error is already distinguishable, so M7 has something meaningful to translate
   rather than a generic exception to guess at.

Category 3 is deliberately the odd one out: categories 1 and 2 are about *tolerating* things this
build doesn't recognize, because tolerating them is what makes a mixed-version network function at
all. Category 3 is different in kind, not degree — a version bump means the *shape* of the format
itself may have changed, not just its content, so there's no safe partial interpretation to fall
back to the way there is for an unrecognized marker or an extra field. Refusing clearly is the
honest response, not a stricter version of the same tolerance.

## Current implementation status (updated 2026-12-26, from reading the code)

- **Category 1:** `ApplicationMessageRouter` returns `DispatchedMessage.Unknown` for reserved and unrecognized markers instead of throwing.
- **Category 2:** extensions now exist (`WireExtensions`, added with ADR-0002) for relay and application frames.
- **Category 3:** codecs throw `UnsupportedProtocolVersionException` on a version mismatch.

## Consequences

- A recognized but unimplemented marker is a log line, not an exception.
- `UnsupportedProtocolVersionException`'s existence (B-1) is retroactively justified by something
  more than "the audit asked for it" — it's the concrete mechanism Category 3 of this policy
  depends on already existing before this ADR could even describe using it.
- A future MLS/group-chat message format, or any other genuinely new wire shape, inherits this
  policy without needing its own version of this conversation.
