---
name: ci-and-merge
description: When CI runs, how long it takes, how work branches reach main (the CI merge job), the debug-branch and debug-latest test releases, and how to read benchmark and golden-route results. Use after a push, before a merge by hand, when CI is red, or when the rider asks when he can test a build.
---
<!-- SPDX-License-Identifier: AGPL-3.0-only
     Copyright (C) 2026 Stefan Gangefors -->

# CI and merging

## When CI builds

- `android.yml` runs only for pushes that change code in `android/` or
  `core/`, or `.github/scripts/third_party.py` (the app build runs it),
  never for Markdown alone. A commit that only touches docs, ADRs,
  `CLAUDE.md`, `.claude/` or other files in `.github/` gets no CI run and
  no `debug-latest`, so there is nothing to wait for. `merge-docs.yml` runs
  for those pushes instead, with no build, test or lint, and fast-forwards
  main within about a minute.
- The CI scripts' tests run in their own workflow (`scripts.yml`, seconds)
  whenever a script changes, without building anything.
- To test a change to `android.yml` before the next code change, start it
  by hand (workflow_dispatch) on the branch.
- A newer push cancels the run still going; the newer run covers both
  commits, so check CI on the newest one. Push each fix as soon as the
  local checks pass, never holding it for a CI run still going: the rider
  tests several fixes at once and wants fast turnaround.

## How long it takes

Medians from push (25 green runs, 2026-09-29): Core 2 min, Android app and
`debug-branch`/`debug-latest` 6 min (at most 9), Benchmark 14 min (at most
16). Golden routes run in the Core job; the Skåne (M0) and border regions
are rebuilt about once a week (cache miss: a few minutes more). The rider can
install `debug-branch` about 6 minutes after a push to a work branch; the
merge into main follows the app build, about 6 minutes after the push.

## Merging into main

The `merge` job in `android.yml` does it: once core and build pass (not the
benchmark) on a Claude work branch (`ccr-*`, `claude/*`), it fast-forwards `main` to
the branch tip and starts main's CI (`debug-latest`, the benchmark
baseline) and CodeQL. `.github/scripts/fast_forward.py` decides. So after
a code push, never wait, poll or schedule a check-in just to merge.

`merge-docs.yml` does the same for pushes that change no code (docs, ADRs,
`CLAUDE.md`, `.claude/`, CI scripts), within about a minute and without a
build. If the branch range changes code it leaves the merge to the code's
own CI run (a notice, "left to the build run"). It shares the `merge-main`
concurrency group with the `merge` job, so they never race.

A build is reported to the rider only once its change is in `main`:
when the merge is blocked, rebase, re-run the checks and push again until
it merges. A build that was not merged replaces the `debug-branch`
download without `main`'s newer changes.

Merge by hand (fast-forward, then push `main`) only where the jobs can't:

- **Main moved on**: order of preference is fast-forward, rebase, merge
  (merge commits are the last resort).
  Rebase the branch (`git fetch origin main && git rebase origin/main`),
  re-run `.claude/scripts/verify.sh` if code changed, then
  `git push --force-with-lease origin <branch>`; CI then fast-forwards
  `main`. The run shows a warning "Not
  merged: main has moved on". Merge `origin/main` into the branch only if
  a rebase is impossible or unwise (shared history others have checked
  out, conflicts that make a rebase unsafe).
- **Workflow files** (`.github/workflows/`): the job's token can't push
  them (`merge-docs.yml` refuses them with a warning). Wait for CI to be
  green on the branch's newest commit if code changed too, then merge by
  hand.

## Releases for Play

A `vMAJOR.MINOR.PATCH` tag on a commit on `main` (only the rider makes
one) runs `android.yml` again on that commit; after core, bench and build
pass and the rider approves the `release-signing` environment, the
`release` job builds the bundle signed with the upload key and keeps it
as the artifact `moto-<version>`. publish, merge and skane-region skip
tags. Setup, cutting a release and a local signed build:
[`docs/release.md`](../../../docs/release.md).

## When CI is red

Use the `ci` agent to find the failing job and step and summarise the log;
never read whole job logs in the main session. A failure on the branch
blocks its merge; fix it next.

- **Benchmark**: compares this build's binary with the last `main` build's
  on the same machine; the job summary shows the table
  (`.github/scripts/bench_compare.py`). A significant regression is more
  than 25 % slower for snapping and routing, or more than 50 % and 5 ms
  slower for the short, memory- and disk-bound region verify and open
  timings (each binary runs twice; each metric keeps its faster result).
  Improvements of more than 10 % are reported too, in the commit message
  (`CLAUDE.md`, Testing and performance, has the rule for accepting one).
- **Golden routes**: a before/after table against the last `main` build;
  a route that breaks its expectations fails the Core job. See
  `core/moto-core/tests/golden/README.md` and the route-scoring skill.
