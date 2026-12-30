# Agent & Contributor Rules (`ggp-tiltyard`)

Read `../ggp-appengine/COMPATIBILITY.md` before modifying match hosting, bot communication, or publishing.

## Non-Negotiable Invariants
1. **Strict GGP gaming protocol compliance**:
   - Never deviate from the GGP wire protocol (`INFO`, `PREVIEW`, `START`, `PLAY`, `STOP`, `ABORT`) between Tiltyard and game players.
   - Send `Content-Type: text/acl` and `Accept: text/delim` over HTTP/1.1 (no `Upgrade: h2c` on plain `http://` bot URLs).
   - Always send `STOP` to computer players when a match terminates (including when a human plays the terminal move), and `ABORT` when a match is aborted.
   - Never abort a match solely because an individual player times out, returns an illegal move, or fails to respond — record the error (`TO`, `IL`, `CE`), substitute a random legal move, and keep the match going.
2. **Backwards-compatible publishing & game reading**:
   - Publish to `matches.ggp.org` using the standard `AUTH`/`DATA` form interface (signing with `A1` RSA-SHA256) and read games from `games.ggp.org` via its standard read API.
   - Never mutate published GDL rulesheets.

Run `../ggp-appengine/tools/ggp check` before committing or deploying.
