// Audit of the rootNodeId marker on Workspace nodes (issue #744, Stage 3.5). READ-ONLY.
//
// Run this before and after backfill-workspace-root-node-id.cypher. It returns one row of counts
// and nothing that identifies a workspace, so the row can be quoted on the (public) issue.
//
//   workspaces               every Workspace node
//   marked                   already have rootNodeId
//   markedButRootMissing     have rootNodeId, but no node with that id is part of the workspace
//   unmarkedWithOneRoot      no rootNodeId, exactly one parentless node: the backfill will mark these
//   unmarkedWithNoRoot       no rootNodeId, no parentless node: the backfill skips these
//   unmarkedWithSeveralRoots no rootNodeId, more than one parentless node: the backfill skips these
//
// After the backfill, unmarkedWithOneRoot should be 0. Anything in the "Missing", "NoRoot" or
// "SeveralRoots" columns is a workspace whose tree is damaged and needs looking at by hand.
//
// Cost: one pass over every workspace node, checking each for a parent.

MATCH (workspace:Workspace)
WITH workspace,
     workspace.rootNodeId IS NOT NULL AS marked,
     EXISTS { (workspace)<-[:PART_OF]-(:WorkspaceNode {id: workspace.rootNodeId}) } AS rootPresent,
     COUNT {
       (workspace)<-[:PART_OF]-(node:WorkspaceNode)
       WHERE NOT EXISTS { (node)-[:PARENT]->(:WorkspaceNode) }
     } AS parentlessNodes
RETURN count(*) AS workspaces,
       sum(CASE WHEN marked THEN 1 ELSE 0 END) AS marked,
       sum(CASE WHEN marked AND NOT rootPresent THEN 1 ELSE 0 END) AS markedButRootMissing,
       sum(CASE WHEN NOT marked AND parentlessNodes = 1 THEN 1 ELSE 0 END) AS unmarkedWithOneRoot,
       sum(CASE WHEN NOT marked AND parentlessNodes = 0 THEN 1 ELSE 0 END) AS unmarkedWithNoRoot,
       sum(CASE WHEN NOT marked AND parentlessNodes > 1 THEN 1 ELSE 0 END) AS unmarkedWithSeveralRoots;
