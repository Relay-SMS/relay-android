# Trial identity

Kristin, 2026-12-12: the hub phone is the main trial identity.
Desktop and tablet inherit the hub trial over the device link and
never mint a separate trial or desktop identity.

## Today (no backend)

- The hub phone records the trial start locally
  (`relay_license` preferences) and evaluates it against the
  largest observed wall-clock time, so winding the clock back
  cannot stretch it.
- The `license_entitlement` sync frame carries the grant plus
  `trial_used` and `trial_ends_at_ms`. A linked tablet stores
  that trial identity stickily: after the hub trial ends it shows
  "Go Pro" / "Upgrade now", never a fresh "Try Pro free", and
  `startTrial` refuses on a device that inherited a used hub
  trial. Desktop consumes the same frame the same way.
- **Local limitation:** uninstalling or wiping the hub phone
  resets its local trial record. There is no server to remember
  it yet. This is accepted until the backend exists; it is not
  hidden from the design.

## Backend trial claim (when the backend exists)

Goal: a wipe/reinstall of the hub phone does not reset the
trial, without building a tracking identity.

- On first trial start, the hub phone generates a random
  256-bit trial-claim secret locally. The claim id sent to the
  backend is `HMAC-SHA256(server_pepper, secret)` computed
  server-side from a blinded presentation — the backend stores
  only the peppered hash, the trial start/end, and nothing else
  (no phone number, no device ids, no IP retention beyond
  abuse-rate-limiting windows).
- The secret is bound to the license identity when one exists:
  a purchased license key's account claim and the trial claim
  resolve to the same backend record, so buying Pro and later
  reinstalling restores both. Before any purchase, the claim is
  anonymous: the backend cannot link it to a person, a number,
  or message content (Relay has no message server at all).
- Reinstall recovery: the claim secret rides the user's own
  backup/export (encrypted with the backup passphrase) and the
  device link, so a restored hub re-presents the same claim and
  the backend answers with the original trial window. A fresh
  install with no backup and no license presents a new claim —
  the backend additionally rate-limits claims per payment
  instrument / store account once a purchase identity exists,
  which is where repeat-trial abuse actually matters.
- Linked devices never claim: they inherit `trial_used` /
  `trial_ends_at_ms` from the hub frame, exactly as today.
- The backend response is a signed entitlement (same verifier
  path as license keys), so offline evaluation and the
  clock-rollback guard keep working unchanged.
