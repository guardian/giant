// Audit of the rootNodeId marker on Workspace nodes (issue #744, Stage 3.5). READ-ONLY.
//
// Run this before and after backfill-workspace-root-node-id.cypher. It returns one row of counts
// and nothing that identifies a workspace, so the row can be quoted on the (public) issue.
//
//   workspaces               every Workspace node
//   marked                   already have rootNodeId
//   markedButRootInvalid     marker does not identify the sole parentless folder in the workspace
//   unmarkedWithOneRoot      no marker, one parentless node, a folder with an id: eligible for backfill
//   unmarkedWithInvalidRoot  no marker, one parentless node, but not a folder with an id
//   unmarkedWithNoRoot       no rootNodeId, no parentless node: the backfill skips these
//   unmarkedWithSeveralRoots no rootNodeId, more than one parentless node: the backfill skips these
//
// After the backfill, unmarkedWithOneRoot should be 0. Investigate invalid, missing or multiple
// roots by hand. The backfill deliberately leaves those workspaces alone.
//
// Cost: one pass over every workspace node, checking each for a parent.

MATCH (workspace:Workspace)
WITH workspace.rootNodeId AS marker, COLLECT {
  MATCH (workspace)<-[:PART_OF]-(root:WorkspaceNode)
  WHERE NOT EXISTS { (root)-[:PARENT]->(:WorkspaceNode) }
  RETURN DISTINCT root
} AS roots
WITH marker, size(roots) AS parentlessNodes,
     CASE WHEN size(roots) = 1 AND roots[0].type = 'folder' THEN roots[0].id END AS validRootId
RETURN count(*) AS workspaces,
       count(marker) AS marked,
       count(CASE WHEN marker IS NOT NULL AND (validRootId IS NULL OR marker <> validRootId) THEN 1 END) AS markedButRootInvalid,
       count(CASE WHEN marker IS NULL AND validRootId IS NOT NULL THEN 1 END) AS unmarkedWithOneRoot,
       count(CASE WHEN marker IS NULL AND parentlessNodes = 1 AND validRootId IS NULL THEN 1 END) AS unmarkedWithInvalidRoot,
       count(CASE WHEN marker IS NULL AND parentlessNodes = 0 THEN 1 END) AS unmarkedWithNoRoot,
       count(CASE WHEN marker IS NULL AND parentlessNodes > 1 THEN 1 END) AS unmarkedWithSeveralRoots;
