// One-off backfill of the rootNodeId marker on Workspace nodes (issue #744, Stage 3.5). WRITES.
//
// Workspaces created after Stage 3.5 was deployed store the id of their root folder as
// workspace.rootNodeId. This sets it on the workspaces that existed before, so that finding a
// workspace's root is an index seek and not a scan of every node in it.
//
// Run order, per stack, playground before production:
//   1. Deploy the Stage 3.5 code first, so workspaces created from then on are already marked.
//   2. Run audit-workspace-root-node-id.cypher and keep the row it returns.
//   3. Run this file.
//   4. Run the audit again. unmarkedWithOneRoot should now be 0.
//   5. Record the date, the stack, the Neo4j version and both audit rows. Counts only on the issue.
//
// What it does:
//   - Sets one property on each Workspace node that lacks it. Nothing else is written.
//   - Only where the sole parentless node is a folder with an id. Investigate other cases by hand.
//   - Safe to re-run: marked workspaces are skipped, so a second run changes nothing.
//   - Commits every 20 workspaces, so it can be interrupted and resumed.
//
// Cost: one pass over every node of every unmarked workspace. Run it outside a heavy ingestion.
//
// `CALL { ... } IN TRANSACTIONS` needs an auto-commit transaction. cypher-shell runs it as it
// stands; in Neo4j Browser prefix the statement with `:auto`.

MATCH (workspace:Workspace)
WHERE workspace.rootNodeId IS NULL
CALL (workspace) {
  MATCH (workspace)<-[:PART_OF]-(root:WorkspaceNode)
  WHERE NOT EXISTS { (root)-[:PARENT]->(:WorkspaceNode) }
  // Collect nodes, not ids: collect(root.id) would silently drop roots with a missing id.
  WITH workspace, collect(DISTINCT root) AS roots
  WHERE size(roots) = 1 AND roots[0].type = 'folder' AND roots[0].id IS NOT NULL
  SET workspace.rootNodeId = roots[0].id
} IN TRANSACTIONS OF 20 ROWS;
