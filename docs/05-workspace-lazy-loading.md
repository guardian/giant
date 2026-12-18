# Workspace lazy loading: staged implementation plan

This is the consolidated implementation plan for
[#744](https://github.com/guardian/giant/issues/744), incorporating the evidence, POC findings,
code review, and the safeguards needed for a complete lazy-loading implementation. It supersedes
the issue body as the plan reviewers should assess; the issue history remains useful as a record of
how the design evolved. It also holds the invariants every PR in the series must stay true to, so
reviews can check a change against a named invariant. Update it in the same PR as any change that
affects it.

**Revised 16 December 2026** after Stage 2 merged (#745), Stage 3 went into review (#931), and an
external review of the rollout. What changed: Stage 2 and Stage 3 are described as built; the
bounded-response contract moves out of Stage 2 into a new Stage 3.6, ahead of Stage 4; full
pagination moves back to a later stage; the pilot gets explicit entry and exit criteria; and every
performance figure is marked as predating the Neo4j 2026.10.2 and Elasticsearch 9.5.7 upgrades.

**Revised 18 December 2026** with Stage 3.6 as built. One rule changed in the building: a capped
refresh of a loaded folder replaces its child list and demotes the folder to incomplete, where this
plan previously said the complete list must be kept. The reasoning is under Stage 3.6.

## Decision requested

Approve the architecture and Phase I direction, subject to the acceptance criteria below.

Reviewers are being asked to agree that:

1. Large workspaces should load incrementally rather than returning the whole tree.
2. Incremental mutations should land before lazy loading is enabled.
3. Workspaces below a configurable threshold should retain the existing eager path.
4. Unknown folder counts may temporarily display as "counts pending", never as a precise but
   incomplete number.
5. Every response must be bounded and must say whether it is complete, including root loads and
   deep-link resolution. A folder over the bound is shown as incomplete, never silently truncated.
   Cursors and "load more" can follow later.

## Context

Very large workspaces are slow to open and can time out because every open fetches the complete
workspace tree from Neo4j, assembles it in Scala, serialises it as one response, and stores it in
Redux. While anything is processing, the frontend can repeat that full operation every 60 seconds.

The tree model and UI already contain useful pieces for incremental loading, but the workspace is
also mutable: folders are upload and move targets, deep links reveal nested entries, and multiple
screens use the workspace tree to choose a destination. Lazy loading therefore has to preserve
folder identity and support the whole workspace workflow, not only expansion on the main workspace
page.

## Evidence and confidence

Playground instrumentation established that whole-tree cost scales with row count. On a 101k-item
workspace, removing status joins reduced Neo4j-to-app drain by 57%, but did not materially reduce
the structural payload. `CYPHER runtime = parallel` did not improve the query.

The lazy-loading POC displayed that workspace's top level in about 2 seconds rather than about 20
seconds, with responsive drill-down, working deep links, stable folder representation, and several
incremental mutation flows.

All of these figures date from May 2026. Neo4j has since moved to 2026.10.2 (#918, 24 November
2026) and Elasticsearch to 9.5.7 with new shard sizing (#919, 4 December 2026). Stage 2's query
plans were re-checked on Neo4j 2026.10.2, but only on a local container against a synthetic
25,000-file workspace. Nothing has been re-measured on playground since the upgrades.

This validates the core approach, not the complete product surface. The following remain unmeasured
and are explicit decision gates:

- Actual 200k to 1m-item behaviour; existing figures are extrapolations.
- The 50k and 300k tier thresholds.
- Wide or flat folders, including whether any exist near the 5,000-child rendering cap. (The cap
  was raised from 3,000 on 22 January 2026, which suggests at least one did.)
- The post-upgrade baseline for every scenario above.
- Aggregate polling under production concurrency.
- Browser memory and server request volume during background backfill.

Performance questions involving Neo4j or cross-service calls must be measured on playground. Local
Docker results do not reproduce the production network topology.

## Prerequisite measurement: largest folder sizes

**Status: not yet run (as of 16 December 2026). Owner and date to be agreed.**

**Why it is needed.** The plan assumes large workspaces are deep, not wide, because very wide
folders are sub-foldered by hand. Nothing has measured that. The answer decides how much of
pagination has to exist before the pilot, so it is a stated prerequisite, not an optional check.

**What it gates.**

- **Hard gate: choosing the pilot allowlist (Stage 5).** No workspace is allowlisted until this has
  been run on production.
- **Input to Stage 3.6.** It sets the cap value. Stage 3.6 can be built with the cap at 5,000 (the
  current rendering limit) if the result is not available in time, provided the cap is a setting and
  not a constant.
- **Does not block** Stages 3, 3.5 or 4.

**Query 1, summary.** Returns one row of counts and nothing that identifies a workspace.

```cypher
MATCH (:Workspace)<-[:PART_OF]-(folder:WorkspaceNode {type: 'folder'})
WITH COUNT { (folder)<-[:PARENT]-() } AS directChildren
RETURN count(*) AS folders,
       max(directChildren) AS largest,
       sum(CASE WHEN directChildren >= 1000 THEN 1 ELSE 0 END) AS atLeast1000,
       sum(CASE WHEN directChildren >= 3000 THEN 1 ELSE 0 END) AS atLeast3000,
       sum(CASE WHEN directChildren >= 5000 THEN 1 ELSE 0 END) AS atLeast5000,
       sum(CASE WHEN directChildren >= 20000 THEN 1 ELSE 0 END) AS atLeast20000
```

**Query 2, detail.** Returns the widest folders with their workspace, so pilot candidates can be
checked. IDs and counts only, no names.

```cypher
MATCH (workspace:Workspace)<-[:PART_OF]-(folder:WorkspaceNode {type: 'folder'})
WITH workspace, folder, COUNT { (folder)<-[:PARENT]-() } AS directChildren
WHERE directChildren >= 1000
RETURN workspace.id AS workspaceId,
       COUNT { (workspace)<-[:PART_OF]-() } AS nodeCount,
       folder.id AS folderId,
       NOT EXISTS { (folder)-[:PARENT]->() } AS isRoot,
       directChildren
ORDER BY directChildren DESC
LIMIT 100
```

**Requirements for running it.**

1. **Environments.** Production is the one that decides. Run it on playground as well, to learn
   whether playground has a wide folder to use in the rebaseline. If it does not, one has to be
   synthesised there.
2. **Access.** Read access to Neo4j on each stack. This needs someone on the development team; it
   cannot be done through the Giant API.
3. **Read-only.** Both queries only read. Run them in a read-only session so that is enforced, not
   assumed.
4. **Dry run first.** Neither query has been executed against a database yet. They use only
   constructs the application already runs on Neo4j 2026.10.2 (`COUNT { }`, `EXISTS { }`, `sum(CASE
   …)`). Run them with `EXPLAIN` and on playground before production.
5. **Cost.** One pass over every workspace folder node, counting its incoming `PARENT`
   relationships. No status probes and no file rows are read. In production, run it outside a heavy
   ingestion.
6. **Handling the output.** This repository is public. Only the summary row from Query 1 goes on the
   issue. Workspace and folder IDs from Query 2 stay in an internal note.
7. **Record.** The date, the stack, the Neo4j version and the Query 1 row for each environment, so
   the result can be cited and the query repeated later.

**What the result decides.** "The cap" is 5,000 unless the result argues for another value.

| Production result | Consequence |
|---|---|
| No folder at or over the cap | Stage 3.6 is a safety contract only. Pagination ("load more") stays the last stage. |
| Folders at or over the cap exist, but none in a pilot candidate | The pilot proceeds and those workspaces are left off the allowlist. Pagination must land before the size threshold replaces the allowlist, if any of them is over the threshold. |
| Folders at or over the cap in a pilot candidate | Pagination moves up to sit with Stage 5. The pilot does not start on those workspaces without it. |
| Many folders between 3,000 and 5,000 | No change of order. Add a folder of that size to the playground rebaseline, since the children query cost about 55 db hits per child locally. |

## Architecture

| Concern               | Design                                                                                                    |
| --------------------- | --------------------------------------------------------------------------------------------------------- |
| Initial load          | Fetch metadata, then a bounded list of root children                                                      |
| Folder expansion      | Fetch a bounded list of direct children with inline file status                                           |
| Folder representation | Folders always remain real `TreeNode`s                                                                    |
| Load state            | A set of loaded folder IDs; a folder whose response was incomplete is never in it                         |
| Mutations             | Refresh the affected parents in one ordered, all-or-nothing batch, preserving loaded descendants          |
| Deep links            | Fetch the ancestor chain with bounded children that always include the next path entry                    |
| Polling               | Poll a workspace aggregate, then refresh status for loaded folders that hold processing files             |
| Counts                | Exact when a subtree is complete; otherwise explicitly pending                                            |
| Flat folders          | Bounded and flagged incomplete from Stage 3.6; "load more" pagination in a later stage                    |

## Invariants

1. **Folders are always real `TreeNode`s.** An unfetched folder is a node with empty children, not
   an expandable leaf. Drag-move, upload targeting, create-subfolder, context menus, and stable sort
   all depend on this structural identity.
2. **The loaded-folder set is authoritative.** It is the sole source of truth for whether a
   folder's children have been fetched in full. An empty loaded folder must remain distinguishable
   from an unfetched one, and a folder whose response was incomplete must never be recorded as
   loaded.
3. **Merges preserve loaded subtrees.** Refreshing a parent must not collapse or discard its loaded
   descendants. Fresh parent and child data is adopted while loaded child trees remain intact.
   Corollary: whatever the children endpoint returns as parent or child data must be complete,
   because the merge adopts it wholesale. This is why the lazy queries return `capturedFromURL` and
   inline processing status, not a folder-shaped subset.
4. **Untouched branches retain object identity.** Selection, focus, and expansion state can hold
   object references, so merges must not rebuild unrelated branches.
5. **Stale responses cannot overwrite newer state.** Partial refreshes run in request order per
   workspace. The same guarantee must hold across the boundary with the eager loader: a whole-tree
   fetch started before a partial refresh must not replace the result of that refresh.
6. **Authorisation lives in each query.** Every lazy read binds the node to an authorised workspace,
   and unauthorised or cross-workspace probes return a clean 404.
7. **Under-threshold workspaces retain eager behaviour.** The common case keeps today's full-fidelity
   path until measurements justify changing it.
8. **Shown counts are honest.** Unknown counts are labelled as unknown. The workspace-level total
   remains exact at every size.
9. **Generic tree components remain shared.** Workspace-aware loading lives in a reusable adapter or
   hook used by every workspace-tree consumer, rather than changing `TreeBrowser`, `Node`, or `Leaf`
   semantics for unrelated consumers.
10. **Partial data never masquerades as complete.** Export, reprocess, upload, capture, destination
    selection, and deep linking must not silently operate on only the loaded subset.
11. **All operations are bounded.** Initial load, expansion, deep-link resolution, status refresh,
    and mutation refresh have explicit response or batch limits, and every bounded response says
    whether it is complete.

## Loading strategy

The initial implementation has two tiers:

| Workspace size                  | Strategy                  | Result                                                                              |
| ------------------------------- | ------------------------- | ----------------------------------------------------------------------------------- |
| Normal, below the measured gate | Existing eager full load  | Full fidelity and existing behaviour                                                |
| Over the gate                   | Bounded on-demand loading | Fast first paint and bounded memory; incomplete subtree counts are shown as pending |

A third, middle tier may be introduced after Phase II measurements:

| Workspace size                   | Possible strategy                                        | Result                                                                   |
| -------------------------------- | -------------------------------------------------------- | ------------------------------------------------------------------------ |
| Large but safe to hold in memory | Lazy first paint followed by bounded background backfill | Eventually restores complete-tree behaviour without blocking first paint |
| Huge                             | On-demand loading only                                   | Memory and request volume stay bounded                                   |

The initial gate may align with the existing 50,000-item warning, but that value is a rollout
hypothesis rather than an architectural constant. A possible 300,000-item backfill ceiling is also
only an estimate until browser memory and request-volume measurements support it.

Rollout allowlisting and the eager/lazy size threshold are separate configuration controls. Raising
the threshold is not described as a complete kill switch because the eager path already times out
for the largest workspaces. An explicit rollout switch can disable lazy loading where eager loading
is still viable without pretending it can rescue genuinely huge workspaces.

## Phase I: usable lazy loading

### Stage 1: targeted folder search

**Status:** merged in PR #740.

Use a targeted Cypher query for blob URIs beneath a folder instead of loading and walking the
complete workspace. This removes one full-tree dependency before the frontend becomes partial.

### Stage 2: backend read primitives

**Status:** merged in PR #745 on 16 December 2026.

As shipped:

- `GET /api/workspaces/:id/metadata` returns workspace metadata including `nodeCount`, without the
  tree.
- `GET /api/workspaces/:id/rootChildren` and `GET /api/workspaces/:id/nodes/:nodeId/children` return
  the parent as a `TreeNode` with every direct child. Child folders are lazy `TreeNode`s with empty
  children and zeroed rollup counts; files carry inline processing status.
- `GET /api/workspaces/:id/nodes/:nodeId/ancestors` returns the root-to-parent path in one round
  trip, with every direct child of every ancestor.
- `GET /api/workspaces/:id/aggregate` returns `fileCount`, `folderCount` (excluding the root),
  `processingTaskCount`, `processingFileCount`, and `failedCount`, with parity tests against the
  eager root rollup.

Known gaps, each owned by a later stage:

- No response is bounded and none says whether it is complete. Stage 3.6.
- The root is found by scanning for the parentless node. Stage 3.5.
- The aggregate probes status for every node in the workspace, folders included. Benchmark it on a
  large playground workspace before Stage 7 polls it. If necessary, separate cheap structural counts
  from volatile status counts or restrict the probes to file nodes.

`processingFileCount` is required to preserve the workspace-level processing progress indicator;
task count alone cannot provide that UI.

### Stage 3: partial-tree store and merge plumbing

**Status:** merged in PR #931 on 17 December 2026. No behaviour change; nothing dispatches the new
thunk yet.

As built, this is deliberately simpler than the per-node state machine this plan first described:

- A `loadedNodeIds` set records which folders have had their children fetched. The eager load
  marks every folder as loaded.
- A pure merge replaces a fetched folder's children, preserves loaded descendant subtrees and
  untouched object identity, and returns the same tree when nothing applied.
- Refreshes are batched. A batch applies only if every fetch in it succeeds, so a same-workspace
  move can refresh source and destination together and the loaded subtree follows the folder.
- Batches run in request order per workspace, so an older refresh cannot overwrite a newer one.
- Loaded IDs are pruned for folders that drop out of the merged tree.

Deferred from the original Stage 3 scope, with owners:

- **Incomplete responses.** The reducer currently marks every fetched folder as loaded. Stage 3.6
  makes an incomplete response leave the folder out of the set.
- **Visible failure and retry.** A failed fetch shows an error and leaves the folder unloaded, so a
  later expand retries. Showing the folder as failed and not as empty is a Stage 5 criterion.
- **Expansions queue behind each other.** The queue is per workspace, not per folder. That is
  right for mutation refreshes. Stage 5 decides whether plain expansions of unrelated folders
  should bypass it.
- **Continuation cursors.** Later pagination stage.

**Acceptance criteria (met in #931):**

- Reducer and utility tests cover merge, subtree preservation, out-of-order responses, batch
  failure, and loaded-folder pruning.
- No merge rebuilds an untouched branch.

### Stage 3.5: root marker and backfill

**Status:** PR #932, approved. The audit and backfill were run on playground on 18 December 2026:
every existing workspace is marked and new ones are marked at creation. The production deploy and
backfill wait on the Christmas change freeze. Removing the scan afterwards is tracked in #933.

The metadata-only endpoint already exists (Stage 2). This stage adds `rootNodeId` to it.

New workspaces store `rootNodeId` at creation. Existing workspaces are backfilled with a one-off
batched script before Stage 5, because the existing giants are the primary beneficiaries of lazy
loading. Backfill every workspace, not only the pilot set: it is the same script and it avoids a
long period with two populations. Retain the parentless-root scan as a compatibility fallback,
log every fallback use, and remove it once the logs show it no longer runs.

The initial load selects the root through the indexed ID path. This removes the cost of finding
the root. It does not bound the cost of returning the root's children; Stage 3.6 does that.

The same marker lets workspace rename and the copy or move to another workspace drop their own
root scans.

This stage is independent of Stage 4 and can proceed in parallel.

### Stage 3.6: bounded children response

**Status:** built, on top of Stage 3.5.

Settle the response contract before anything consumes it. Stage 4 is the first consumer, because
it refreshes parents in every workspace, eager ones included. If a refresh could return a capped
list without saying so, the merge would replace a complete child list with a truncated one.

As built:

- `children`, `rootChildren`, and `ancestors` return at most `workspaces.maxChildrenPerFolder`
  children per folder. The default is 5,000, the frontend's existing rendering limit, and it can be
  overridden in `site.conf` without a code change.
- The returned folder's data carries `childCount`, its true number of direct children, and
  `childrenComplete`, which is false when the list was cut. Both are absent from the eager
  whole-tree response, which is always complete.
- The order is total, so a cut returns the same children every time: folders before files, then
  name ignoring case, then id. Folders come first so that a capped folder keeps its subfolders
  reachable while there is no "load more".
- The limit is applied before the per-child creator, remote-ingest and status lookups, so those are
  paid only for the children returned. Choosing them still reads the type and name of every child,
  so query cost grows with the folder even though the response does not. `childCount` is read from
  the folder's relationship degree and does not visit the children.
- `ancestors` puts the child that continues the path first in the order at every level, so a
  deep-link target is returned however far down a large folder it sorts.
- The store never records a folder as loaded from an incomplete response.

**A capped refresh replaces the child list.** This plan first said the store must never replace a
complete child list with an incomplete one. That keeps a list that is known to be stale: after a
delete or a rename in a folder that has grown past the cap, the store would go on showing the old
list and calling it complete. As built, the capped list replaces the old one and the folder leaves
the loaded set, so it shows as incomplete with its true count. The protection for eager workspaces
moves to Stage 4: a refresh that comes back incomplete there falls back to the full reload.

Left for later stages:

- **Rendering an incomplete folder (Stage 5).** The generic `TreeBrowser` shows a "N files. Click
  to load..." stub in place of any folder holding 5,000 or more children, so with the cap at its
  default a capped folder renders as that stub and not as a partial list. Stage 5 decides what an
  incomplete folder looks like, including the true count and whether column sorting is disabled or
  labelled, since a client-side sort would order only the children that happen to be present.
- **An incomplete folder reverts to unfetched when its parent is refreshed (Stage 5).** The merge
  preserves the subtree of loaded folders only, so the parent's fresh placeholder replaces an
  incomplete folder's partial list and its count. That is honest, but the folder must be fetched
  again when it is next shown.
- Continuation cursors, "load more", and any pagination UI.

This stage's cap value depends on the largest-folder measurement described under "Prerequisite
measurement: largest folder sizes", which also decides whether pagination has to move up to sit
with Stage 5. It has not been run yet, which is why the cap is a setting.

**Local profile (Neo4j 2026.10.2 container, synthetic folder of 20,040 children; database work
only, not latency):** about 202,000 db hits to return 50 children and about 355,000 to return
5,000, against 1,082,000 for the unbounded Stage 2 query on the same folder. Selecting the children
costs about 10 hits per child in the folder; each returned child costs about 31 more.
Re-measure on playground with the wide-folder scenario in the rebaseline.

**Acceptance criteria (met):**

- A synthetic flat folder demonstrates that response size is capped independently of folder size.
- Tests cover stable ordering, the completeness flag at, below and above the cap, and a deep-link
  target beyond the cap.
- A folder is never recorded as loaded from a capped response, including a folder that was loaded
  before it grew past the cap.

### Stage 4: incremental mutations

Land incremental mutations before enabling lazy loading. A full reload is both expensive and
incorrect under a partial tree because it discards expanded subtrees and their load state.

Audit mutation entry points, not only Redux thunks. The required surface includes:

- File upload, including drag-and-drop and modal upload.
- Capture from URL and its remote-ingest placeholder.
- Add resource to workspace.
- Create folder.
- Rename item.
- Move within and between workspaces.
- Copy within and between workspaces.
- Remove item or delete resource.
- Reprocess a file or folder.
- Rename workspace, sharing changes, visibility changes, and ownership changes.

Mutation endpoints should return authoritative affected-parent IDs where practical. The client
refreshes those parents and preserves loaded descendants. A move refreshes every source parent plus
the destination. Metadata mutations refresh metadata only.

Order of work, smallest risk first:

1. Metadata-only actions. Workspace rename also renames the root node on the server, so the
   metadata refresh must update the root node's name in the store.
2. Rename item, then the other single-parent mutations. The children endpoint returns zeroed
   folder rollups, so recompute counts for fully loaded subtrees before enabling these refreshes.
3. Bulk moves last. Moves already run as five parallel batches. Collect the affected parents,
   refresh each once, and apply source and destination together.

The boundary with the eager loader needs its own fix and test. The 60-second poll and the manual
refresh still replace the whole tree, outside the Stage 3 refresh queue. If one is in flight when
a mutation's parent refresh lands, its older snapshot can revert the change on screen. When a
partial refresh completes while an eager fetch for the same workspace is in flight, request that
fetch again, reusing the repeat-request mechanism the eager loader already has.

For a parent whose child list is incomplete, a refresh must not mark the parent complete. A new
entry that falls outside the returned children need not appear immediately, but the count and the
incomplete marker must stay correct. The Stage 3.6 store already guarantees the first part.

**The eager tree stays fully loaded.** In a workspace on the eager path, a refresh that would
leave the tree not fully loaded falls back to the full reload. Two things cause that: a response
that comes back incomplete, and a new folder whose contents are unknown, as a folder upload
creates. Every folder there is expected to be complete: exports and reprocessing still read the
tree in the store, and there is no fetch-on-expand or "counts pending" display until Stage 5.
Until Stage 5 there is only the eager path, so in this stage the rule needs no mode check. Stage 5
retires it for lazy workspaces.

**Reprocess folder keeps the full reload in this stage.** It changes processing status through a
whole subtree and a parent refresh covers one level. Stage 5 disables it for lazy workspaces until
it has a targeted query, so nothing is lost by leaving it. Reprocessing one file refreshes that
file's parent.

Both exceptions were agreed on 18 December 2026. The alternative was to bring fetch-on-expand and
"counts pending" forward from Stage 5, roughly doubling this stage.

Remote-ingest jobs are a parent-scoped overlay or are returned authoritatively by the mutation. They
must remain visible without requiring the eager endpoint's whole-tree mixin.

The stage ships as four PRs:

| Part | Scope |
| ---- | ----- |
| 4a   | Backend: in-progress Capture from URL placeholders in the children, root and ancestors reads |
| 4b   | Frontend foundation: recompute counts for fully loaded subtrees after a merge, the eager-boundary fix, the fully-loaded fallback; then the four metadata actions and rename item |
| 4c   | Create folder, delete, remove, add resource, reprocess one file, and the upload and capture completion callbacks |
| 4d   | Moves, including bulk and cross-workspace |

**4a as built.** The whole-tree load shows a placeholder leaf for each unfinished task of a capture,
in a folder named after the capture. Only that load added them, so refreshing one folder would
have dropped them, and with nothing left processing the 60-second poll that restores them can stop.
The lazy reads now place them where the whole-tree load does:

- The folder the user captured into gains a stand-in folder holding the task leaves, when nothing
  in it has the capture's name yet. The stand-in is not in the database, so its children come with
  it and it is marked complete: there is nothing to fetch for it.
- The capture's own folder, once it exists, gains the task leaves directly.
- Whether the capture's folder exists is asked of the database and not of the children already
  read, since a folder over the cap may hold it beyond the cut. Placeholders are added on top of
  the cap and are included in `childCount`.

Each lazy read now also runs the workspace's in-progress capture query, as the whole-tree load
already does. That query has no index on the workspace id. Check it in the playground rebaseline
before Stage 5 makes these reads the hot path.

**4b as built.** Frontend only. It needs 4a deployed first: without the placeholders in the
children read, renaming something in a folder with a capture running would hide that capture.

- `refreshWorkspaceFolders` is the one entry point for a mutation's refresh. It fetches the given
  folders through the Stage 3 queue, then applies the fully-loaded rule: if a folder is still not
  loaded afterwards, or a folder to refresh is not in the store, it calls the full loader.
- The store recomputes folder counts after every merge, with the server's rollup arithmetic, for
  each folder whose whole subtree is loaded. A folder with an unloaded descendant keeps the counts
  it has. That case cannot arise before Stage 5, which replaces those counts with "counts pending".
- A child folder that arrives marked complete, which is a capture's stand-in, is taken as delivered
  and recorded as loaded, so a running capture does not force the full reload.
- When a partial refresh or a metadata refresh lands while a whole-tree fetch for the same
  workspace is in flight, that fetch's response is dropped and the fetch repeated. Repeated
  mutations during a slow whole-tree fetch therefore delay the poll's result until they stop. The
  tree stays current through the partial refreshes in the meantime.
  Only a fetch that began before the refresh was requested is dropped. One that began afterwards
  read the database after the change was saved, so it is left alone. A sequence number orders the
  two, not the clock.
- Rename, sharing, visibility and ownership changes refresh the workspace's metadata only. Rename
  item refreshes the item's parent.
- A targeted refresh that fails shows its error and leaves the tree as it was. It does not fall
  back to the full reload, which would most likely fail the same way.

**4c as built.** Frontend only, on the 4b foundation.

- Create folder fetches the new folder in the same batch as its parent, using the id the server
  already returns, so the folder arrives loaded and nothing falls back.
- Remove from workspace refreshes the folder the item was in.
- Delete and reprocess one file act on a blob, which can be in a workspace more than once. They
  refresh every folder in the store that directly holds a file with that blob's URI.
- An upload refreshes its target folder when it finishes. An upload that created folders falls
  back to the full reload under the fully-loaded rule, since their contents are not known.
- Capture from URL refreshes the folder captured into. With 4a, the response carries the capture's
  placeholder.
- "Add to workspace" in the document viewer never refreshed anything: it calls the API directly
  and the workspace is not on screen. The thunk for it had no callers and is removed.

After 4c the full loader is called by the initial load, the route change, the poll, the manual
refresh button, the workspace picker in the "Add to workspace" dialog, the fully-loaded fallback,
reprocess folder, and move and copy, which are 4d.

**4d as built.** Frontend only.

- A move refreshes the folders its items left and, when the destination is in the same workspace,
  the folder they arrived in. The source folders are found once, before anything moves, from each
  item's actual parent in the store and not from the selection.
- A bulk move keeps its five parallel batches and its once-a-second throttle. Each throttled call
  now refreshes the affected folders together in one batch, where it used to reload the tree.
- A move to another workspace refreshes the source folders only. A copy to another workspace
  refreshes nothing: the source is unchanged. In both cases the destination is not in the store,
  and it loads when the user opens it. Copying within a workspace is not offered in the interface;
  that path keeps the full reload.

Found while doing this and left alone:

- A failed move or copy shows no error. Both thunks dispatch a function that builds the error
  action and never dispatch the action itself.
- The copy endpoint reads the source workspace's whole tree once for every item copied
  (`getWorkspaceContents` in `Workspaces.copyItem`). That is a backend cost on large workspaces
  that lazy loading does not remove.

With 4d, Stage 4's acceptance criteria are met except where the two agreed exceptions apply.

**Acceptance criteria:**

- No mutation thunk, service callback, upload completion callback, capture completion callback, or
  metadata action invokes the full workspace loader, other than through the fully-loaded fallback
  and for reprocess folder.
- In-progress captures stay visible through a parent refresh.
- Concurrent expansion and mutation responses cannot restore stale children.
- A mutation in a folder over the cap leaves the eager tree complete, by way of the full reload.
- An eager fetch started before a mutation cannot revert that mutation on screen.
- Moving a non-selected dragged item refreshes its actual source parent.
- Cross-workspace copy and move refresh both workspaces without loading either complete tree.
- Existing mutation workflows have focused tests.

### Stage 5: lazy flip behind rollout controls

Enable lazy loading for an allowlist of pilot workspaces first, with an explicit off switch, then
widen by a measured size threshold once the pilot exit criteria under "Release gates" are met.
Normal workspaces continue to use the eager endpoint unchanged. A pilot may exclude workspaces
that contain a folder over the Stage 3.6 cap. It must not silently truncate them.

Create a reusable workspace-aware tree adapter or hook that combines expansion state, node load
state, children fetching, incomplete folders, and retry behaviour. Use it in every direct workspace
tree consumer:

- The main workspace page.
- Capture-from-URL destination selection.
- Add-to-workspace destination selection.

The generic `TreeBrowser` remains unaware of backend loading semantics.

Required behaviour:

- Each folder has explicit loading, failure, retry, and incomplete states. "Load more" arrives
  with pagination. An incomplete folder shows the children it has with its true count, and its
  column sorting is disabled or labelled. The generic tree's existing stub for folders of 5,000 or
  more children must not hide a capped folder's partial list.
- An expanded folder that a parent refresh has returned to unfetched is fetched again.
- Expanding an unfetched folder starts one request; collapsing and re-expanding does not duplicate
  it.
- Aggregate data loads asynchronously and does not block first paint.
- Workspace processing progress uses aggregate `processingFileCount`.
- Manual refresh preserves the partial tree and refreshes metadata, aggregate data, visible status,
  and loaded folders rather than calling the eager endpoint.
- In-progress remote jobs remain visible in the correct folder.
- `Download all text` and folder downloads are disabled unless their scope is complete, or use a
  server-side targeted URI-and-path query. They must never export only the loaded subset while
  claiming completeness. A server-side query returns every URI-and-path pair, so a file that
  appears in two folders keeps both provenance paths.
- "Reprocess Errored" is not gated by an unknown client count.
- Folder reprocessing is disabled for lazy workspaces until it uses a targeted descendant query and
  bounded or asynchronous execution. The current backend implementation loads the complete tree and
  reprocesses blobs sequentially, so changing only the button visibility is insufficient.

Telemetry records:

- First-paint duration by eager/lazy path and workspace size.
- Children fetch latency, and how often a response is incomplete.
- Aggregate latency.
- Request, retry, and failure counts.
- Stale-response suppression.
- Requests and rows fetched per session.
- Browser memory where practical.

The Stage 5 PR description includes the current regression ledger so reviewers verify every accepted
temporary loss explicitly.

## Phase II: near parity

### Stage 6: deep linking

When a target is not loaded, call the bounded ancestors endpoint, materialise the path, then reuse
the existing reveal logic to expand ancestors and focus the target. A folder target is also expanded
when appropriate.

This stage is required before the rollout widens beyond the allowlist: opening a shared link into
a large workspace is a core workflow. Test focus and keyboard navigation after the path appears,
including collapse and re-expand, to keep the fixes from #757.

**Acceptance criteria:**

- One backend round trip materialises the path.
- Targets beyond the Stage 3.6 cap can be revealed.
- Wide, deep, moved, deleted, inaccessible, and root targets are covered.
- A stale deep-link response cannot modify a subsequently opened workspace.

### Stage 7: polling under partial load

Poll the aggregate to decide whether work remains. Refresh only currently loaded file statuses in
bounded batches; do not refetch the whole structure.

Try the simplest refresh first: refetch the children of loaded folders that contain a processing
file. That needs no new endpoint, and the children query already checks workspace membership. Only
if that proves too chatty, add a bounded status-by-node endpoint that checks membership
server-side, reusing the status mapping from the earlier structure/status split prototype but not
its workspace-wide scan.

Keep the aggregate off the first-paint path. Poll only while the tab is in the foreground, and
show when totals were last refreshed.

The status refresh updates file stages and recomputes counts only for complete loaded subtrees. The
workspace header uses exact aggregate values. Structural changes made by other users remain a
documented manual-refresh behaviour unless a separate structural-version mechanism is introduced.

Benchmark aggregate polling and status batch sizes on playground before enabling the normal interval.
Include the number of simultaneously open clients in the load assessment, not only single-request
latency.

## Phase III: counts and loaded feel

Make one evidence-based decision after Phase II measurements rather than building every option.
Measure structural counts separately from processing and failure counts: #770 and #922 showed that
processing files and outstanding tasks are not interchangeable. Extend the aggregate parity tests
to cover partial trees, moves, and files referenced more than once. Whatever is chosen, the
starting point is exact counts for fully loaded subtrees, an explicit unknown elsewhere, and an
on-demand count where a decision depends on it.

### Option A: bounded background backfill for a middle tier

After first paint, progressively fetch remaining pages and folders for workspaces proven safe to hold
in browser memory. The scheduler must be cancellable, throttled, deduplicated, and subordinate to
user-initiated requests. It stops at explicit memory, request, and workspace-size budgets.

As a subtree completes, client-side count recomputation makes its counts exact. This can restore the
loaded feel for the middle tier without server-side per-folder counters.

### Option B: server-computed folder counts

Compute exact folder rollups on demand. Benchmark variable-length descendant aggregation on the
largest representative workspace before selecting this option. Cache results with explicit
staleness semantics for volatile processing data.

### Option C: denormalised counters

Store rollup counters on folders for O(1) reads. This is selected only with a complete correctness
design covering add, delete, subtree move, ingestion transitions, retries, failures, every ancestor,
transaction boundaries, repair jobs, and reconciliation tests.

Do not call Phase III "full parity" until exact count and status semantics have been selected and
validated. Continuing to show "counts pending" for partially loaded folders in huge workspaces may
be the better product decision than accepting fragile counters or expensive reads.

## Decision log

- **Children fetch returns status inline**, with no separate per-folder status round trip. The POC
  confirmed this is cheap because it is scoped to one folder.
- **Per-folder children fetch is an index seek.** The known-node and root predicates are separate
  queries because OR-ing them defeats the `WorkspaceNode.id` index (about 1,600 db hits against
  about 9 on an 800-node workspace). Finding the root scans until the Stage 3.5 marker lands.
- **Ancestors returns the whole path in one round trip.** The POC's sequential per-level fetch made
  deep links cost one round trip per level.
- **The aggregate endpoint is separate from metadata**, so status probes that may be slow at giant
  sizes never block first paint.
- **Bounded reads are ordered folders first, then name, then id.** Name order alone could cut a
  capped folder's subfolders out of the response and leave them unreachable until pagination exists.
  The id is the tie-break because names are not unique within a folder.
- **The child count and completeness flag live on the folder's own data.** The merge already adopts
  a fetched parent's data wholesale, so they reach the store with no new state. The loaded-folder
  set stays the only record of what is complete.
- **A capped refresh replaces a complete list and demotes the folder.** Keeping the old list would
  show stale children as complete. Eager workspaces are protected by the Stage 4 full-reload
  fallback instead.
- **The size threshold is not a kill switch.** An earlier note said raising it above the largest
  workspace reverts everything to the eager path. That cannot rescue workspaces where the eager path
  already times out, so the off switch is a separate rollout control.

## Deferred optimisation: caching and ETags

Caching remains useful for stable metadata, aggregates, or complete structural pages, especially
after structure and status are separated. It does not replace lazy loading because a cold first load
still pays the full row cost, and the failure case is largest during active ingestion when status is
changing.

Revisit response caching and ETags after lazy traffic is measured. Cache keys must include structural
version and pagination inputs; partial pages must not be served against an incompatible tree version.

## Deferred experiment: folder search filter size

Folder search sends two Boolean clauses per blob URI beneath the folder. Benchmark a compact,
bounded set filter that still matches extracted child documents, within Elasticsearch's terms
limit. Neo4j stays authoritative for membership, moves, and permissions. This is independent of the
lazy-loading stages.

## Known regressions and retirement

| Regression for lazy workspaces                                       | Introduced | Retired or mitigated by                                          |
| -------------------------------------------------------------------- | ---------- | ---------------------------------------------------------------- |
| Per-folder rollup counts unavailable on incomplete branches          | Stage 5    | Complete-subtree recomputation; final policy chosen in Phase III |
| File status does not auto-refresh                                    | Stage 5    | Stage 7                                                          |
| Deep links reveal only loaded nodes                                  | Stage 5    | Stage 6                                                          |
| Other users' structural changes are not discovered by status polling | Stage 7    | Manual refresh, or a later structural-version mechanism          |
| Full-tree export is unavailable                                      | Stage 5    | Server-side targeted URI/path query, or complete loaded scope    |
| Folder reprocessing is unavailable on incomplete trees               | Stage 5    | Targeted descendant query plus bounded/asynchronous execution    |
| Folders over the cap are shown incomplete, with no way to load more  | Stage 3.6  | Pagination stage ("load more")                                   |

The following are Stage 5 acceptance criteria rather than accepted regressions:

- In-progress remote ingests remain visible.
- Capture and add-to-workspace modals can navigate below depth one.
- Folders over the cap are bounded and shown as incomplete with their true count.
- Processing progress remains accurate through the aggregate.
- Loading failures are visible and retryable.

## Release gates

### Pilot entry

No allowlisted workspace goes lazy in production until:

- The largest-folder measurement has been run on production and its result recorded.
- Every workspace-tree consumer can reach folders below depth one.
- No child, root, or ancestors response is unbounded, and an incomplete one says so.
- No mutation or completion callback triggers a full workspace fetch.
- Stale responses cannot overwrite newer state, including across the eager boundary.
- Partial exports and partial reprocessing are impossible.
- Counts, progress, and loading states are honest.
- Remote-ingest placeholders remain visible.
- Under-threshold eager behaviour remains unchanged.
- Pilot workspaces have `rootNodeId` set, and the scan fallback logs when it runs.
- An off switch returns a pilot workspace to the eager path without a deploy.

### Pilot exit

The existing measurements do not support a numeric rollout threshold: 50,000 items sits between a
measured 31,401-item workspace (about 3 seconds eager) and a measured 101,021-item one (7.4 seconds
to first byte, about 20 seconds in the browser), both from May 2026. The budgets below are
proposals to be tuned after the playground rebaseline, not derived figures.

The allowlist is replaced by a size threshold only when:

- Lazy time to a usable root is at or under 3 seconds at the 95th percentile on every pilot
  workspace, cold.
- Folder expansion under the cap is at or under 1.5 seconds at the 95th percentile.
- No lazy request is slower than 10 seconds at the 99th percentile, leaving a sixfold margin under
  the 60-second load balancer limit.
- Normal workspaces reach a usable root within 10% of the rebaselined eager figure.
- The root scan fallback has not run for a pilot workspace.
- Two weeks of use, covering at least one active ingestion into a pilot workspace, have produced
  no partial export, no missing remote ingest, no reverted mutation, and no folder shown empty when
  it is not.
- Cold deep links work (Stage 6), including into a folder over the cap.

Set the threshold at the smallest workspace size where the rebaselined eager path takes more than
5 seconds to a usable root at the 95th percentile. If that lands between 30,000 and 100,000 items,
use 50,000 so the gate stays aligned with the existing warning.

### Later phases

Phase II polling may be enabled only when the aggregate has been measured at representative
workspace size and client concurrency (proposed budget: at or under 1 second at the 95th percentile
with five concurrent viewers on the largest pilot workspace), and status updates cannot alter
unloaded structure.

Phase III proceeds only after telemetry shows whether users need backfill, exact folder counts, or
continued bounded on-demand behaviour.

## Testing strategy

Backend integration tests cover endpoint shape, authorisation, the response cap, aggregate parity,
path materialisation, empty results, and cross-workspace probes.

Frontend unit tests focus on pure merge, count, incomplete-response, request-ordering, and pruning
logic. Component tests cover each workspace-aware tree consumer, loading and retry states, deep-link
reveal, and guards around incomplete exports and reprocessing.

Rebaseline on playground before the threshold is chosen, since every existing figure predates the
database upgrades. This does not block Stages 3 to 4.

| Scenario                               | What to measure or verify                                                           |
| -------------------------------------- | ----------------------------------------------------------------------------------- |
| Normal workspace                       | No regression in time to a usable root, navigation, or count accuracy               |
| Original large nested workspace        | Cold and warm time to a usable root, expand latency, rows and bytes per request     |
| Wide root and wide nested folder       | Latency at the cap, database work before the limit, cold-link reveal beyond the cap |
| Active ingestion with multiple viewers | Aggregate and polling load, progress accuracy, time until completion is visible     |

Extend the upload-to-processed E2E scenario from #846 to exercise the pilot.

End-to-end playground checks cover:

- A normal eager workspace.
- A 100k+ deep workspace.
- A flat workspace or folder larger than the cap.
- A deep-linked target beyond the cap.
- Mutation during an in-flight expansion.
- Upload and capture into a nested folder.
- A public workspace viewed by a non-follower.
- Active processing with aggregate and loaded-file polling.

## Delivery sequence

| Order | Stage              | Purpose                                             | User-facing change                       |
| ----- | ------------------ | --------------------------------------------------- | ---------------------------------------- |
| 1     | Stage 1            | Targeted folder search                              | Already shipped                          |
| 2     | Stage 2            | Metadata, children, ancestors, and aggregate APIs   | Merged (#745); additive                  |
| 3     | Stage 3            | Partial-tree store and ordered, atomic merge        | Merged (#931); internal                  |
| 4     | Stage 3.5          | Root marker, with backfill for existing workspaces  | PR #932; none, performance substrate     |
| 5     | Stage 3.6          | Bounded responses with a completeness signal        | Built; none, contract                    |
| 6     | Stage 4            | Incremental mutations across all entry points       | Faster mutations; eager view retained    |
| 7     | Stage 5            | Lazy loading for an allowlist, then a measured gate | Fast, bounded access to large workspaces |
| 8     | Stage 6            | Deep-link materialisation                           | Restores deep-link reveal                |
| 9     | Stage 7            | Aggregate and loaded-file polling                   | Restores live processing status          |
| 10    | Phase III decision | Backfill, counts, or continued pending state        | Chosen from measured need                |
| 11    | Pagination         | Cursors and "load more" for folders over the cap    | Removes the manual sub-foldering chore   |

Each stage is independently reviewable and ships green. Nothing enables lazy behaviour for users
until Stage 5, and Stage 5 begins with an explicit allowlist before the size gate is widened.
Stages 3.5 and 3.6 are both small backend changes and can proceed in parallel with each other.
Stage 6 must land before the allowlist is replaced by a size threshold.

## References

- Stage map and status: [#744](https://github.com/guardian/giant/issues/744)
- Performance epic: [#369](https://github.com/guardian/giant/issues/369)
- POC: branch `ljh-lazy-loading-poc` and its `POC_KNOWN_LIMITATIONS.md` (reference, not for merge)
