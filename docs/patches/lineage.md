# Historical lineage and official comparison

## Verified inputs

[Lineage index](lineage.json) keys each physical path by ID, SHA-256, bytes, declared base, manifest position, original commit when supplied, original slot and reverse replacements. Paths start at `fleet-old-resourse/`. All six source hashes and 124 member hashes match the [frozen inventory](../archive/patch-manifest.json). The four port manifests reference the original series digest. Replacement original digests match. The additive baseline references the reuse manifest digest. No unlisted patch in the two inventory directories. Preserve the [archive exclusions](../archive/patch-inventory.md).

| Family | Verified order and limits |
|---|---|
| P01–P51 | Original manifest sequence on da7f44c4. Shallow history lacks that base. B-002 prevents a reconstructed original result. |
| A, v4.94.0 | Substitute A at slots 01, 04, 26, 34, 35, 38, 39, 44, 45, 50, 51. AF1–6 follow the 51-slot prefix. Inputs verified. |
| Reuse, v4.94.1 | Zero new files. A prefix including follow-ups then P52–60 from baseline.json. Only this order has a reconciled local receipt. |
| B, v4.95.0 | Same eleven substitution positions with B bytes. BF1–8 follow in declared order. No verified binding to the additive stack. |
| C, v4.96.0 | Manifest positions 1–11 substitute the same slots. Positions 12–19 are CF1–8, 20–27 replace P52–59, position 28 is CF9. P60 has no replacement. Its inclusion in any claimed target result remains unverified. |

[Effective stack](effective-stack.json) checks 49 unchanged numbered inputs + 11 conflict replacements + six follow-ups against receipt paths, digests and order. The canonical compact sorted JSON stack hash is `ef3745c6f669d120b9a42e8f9506be2f9ae2ceda32db89aa7ea3dd2a8e5dcfd2`. The 66 direct first-parent links end at tree `3581cdec039730eaa0ec3c4415e58b5d97cec33f`. Intermediate commits are associated by position. This check cannot prove byte-to-tree derivation without replay.

## Prefix and overlap review

The [ledger](patch-ledger.json) gives every follow-up its earlier same-manifest entries and required behavior slots. Expand numbered slots through the family substitutions above. Manifest order alone cannot bind an inherited prefix. F1 targets the migrated schema, F2 the schedule editor, F3 monitoring and F4 the enum test boundary. AF5 alone adjusts the legacy Android batch call. AF6 matches BF5/CF5 profile fixtures. B/C F6 covers Play selection, F7 refreshes mocks, F8 tests writes. CF9 also needs the DPC template from C01 and tests native MFA. CF9 has no B counterpart.

B-003 remains open. Under `compatibility/74050d0ebf40a13febb3b1a1d9273072a9a9a9a0/`, `PORT.md:54–56` records eight follow-ups and tree `8f298a343f9ae2c79b822a9f13bd6d9043a4a4ff`. The working series has nine. `Fleet-Rolling-Baseline-and-Maintained-Patch-Stack-task.md:43` reports `60181f3a344de643017d3f536e9a4612fd1eaea5`. Neither identifies the current prefix and result uniquely. Require maintainer-supplied parent stack hash, ordered prefix and predecessor evidence, explicit P60/CF9 treatment, matching tree and validation receipt. Do not select either candidate.

- 100 distinct file hashes, 16 duplicate groups and 24 extra byte copies. The 93 edit signatures group ordered additions and removals by path ignoring context, offsets and header-like lines. The 18 shared signatures are review hints. P44 and P45 retain common edits through every port.
- P21 and P22 reverse all five pre/post blob pairs and changed lines. This is a return to prior content. No dependency cycle is required. P34 → P39 → P44 changes presentation twice. P36 → P42 changes entitlement outcome. Keep the final restrictions and hold licensing independently.
- [Evidence](source-evidence.json) records changed, omitted and added file sections per replacement. B01/C01 omit original software worker and setup test paths. Recheck native installation separately via BF6/CF6. All 26 and 51 ports move editor work to ProfileForm. Slot 51 drops both modal hunks and mdm.ts. C55 drops go.mod and C56 drops five source/test paths. Require the original behavioral tests despite these omissions.

## Comparison method

Pinned [official source](../archive/official-baseline.md) at `74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`. Verified complete tree identity and Git blob hashes for 112 matching paths and nine supporting files. For every diff section the evidence gives one-based patch lines, index pre/post IDs where available, same-path exact index predecessors, changed declarations and hunk ranges. Short IDs can collide. Candidate edges may span unrelated versions or reversals. Only declared substitutions and the receipt establish lineage.

Each hunk was compared as contiguous lines including context, ignoring final newline and offset. A positive number gives the first official line, zero means no match, null means empty side. Of 3,903 hunks, 2,116 concern 234 absent paths, 1,149 match only before, 39 only after, one both and 598 neither on an existing path. Missing paths may indicate moved behavior. Context matches do not establish applicability, entitlement or runtime parity.
