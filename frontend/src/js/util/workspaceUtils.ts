import * as R from "ramda";
import {
  isWorkspaceLeaf,
  isWorkspaceNode,
  Workspace,
  WorkspaceEntry,
} from "../types/Workspaces";
import { isTreeLeaf, isTreeNode, TreeEntry, TreeNode } from "../types/Tree";
import { ProcessingStage } from "../types/Resource";
import { useRouteMatch } from "react-router-dom";

export function findNodeById(
  root: TreeNode<WorkspaceEntry>,
  targetId: string,
): TreeNode<WorkspaceEntry> | undefined {
  if (root.id === targetId) {
    return root;
  }
  for (const child of root.children) {
    if (isTreeNode(child)) {
      const found = findNodeById(child, targetId);
      if (found) return found;
    }
  }
  return undefined;
}

// The folder that directly holds the entry with this id, whether that entry is a file or a folder.
export function findParentNode(
  root: TreeNode<WorkspaceEntry>,
  entryId: string,
): TreeNode<WorkspaceEntry> | undefined {
  for (const child of root.children) {
    if (child.id === entryId) {
      return root;
    }
    if (isTreeNode(child)) {
      const found = findParentNode(child, entryId);
      if (found) return found;
    }
  }
  return undefined;
}

// The folders that directly hold any of these entries, found in one pass over the tree.
export function findParentNodesOf(
  root: TreeNode<WorkspaceEntry>,
  entryIds: ReadonlySet<string>,
): TreeNode<WorkspaceEntry>[] {
  const holdsOne = root.children.some(({ id }) => entryIds.has(id));
  return [
    ...(holdsOne ? [root] : []),
    ...root.children
      .filter(isTreeNode)
      .flatMap((child) => findParentNodesOf(child, entryIds)),
  ];
}

// The folders that directly hold a file with this blob URI. The same blob can be in a workspace
// more than once.
export function findParentNodesOfBlob(
  root: TreeNode<WorkspaceEntry>,
  blobUri: string,
): TreeNode<WorkspaceEntry>[] {
  const holdsBlob = root.children.some(
    ({ data }) => isWorkspaceLeaf(data) && data.uri === blobUri,
  );
  return [
    ...(holdsBlob ? [root] : []),
    ...root.children
      .filter(isTreeNode)
      .flatMap((child) => findParentNodesOfBlob(child, blobUri)),
  ];
}

const descendantCounts = (children: TreeEntry<WorkspaceEntry>[]) => {
  const counts = {
    descendantsLeafCount: 0,
    descendantsNodeCount: 0,
    descendantsProcessingTaskCount: 0,
    descendantsProcessingLeafCount: 0,
    descendantsFailedCount: 0,
  };
  for (const { data } of children) {
    if (isWorkspaceLeaf(data)) {
      counts.descendantsLeafCount += 1;
      if (data.processingStage.type === "processing") {
        counts.descendantsProcessingTaskCount +=
          data.processingStage.tasksRemaining;
        counts.descendantsProcessingLeafCount += 1;
      } else if (data.processingStage.type === "failed") {
        counts.descendantsFailedCount += 1;
      }
    } else {
      counts.descendantsLeafCount += data.descendantsLeafCount;
      counts.descendantsNodeCount += 1 + data.descendantsNodeCount;
      counts.descendantsProcessingTaskCount +=
        data.descendantsProcessingTaskCount;
      counts.descendantsProcessingLeafCount +=
        data.descendantsProcessingLeafCount;
      counts.descendantsFailedCount += data.descendantsFailedCount;
    }
  }
  return counts;
};

// The lazy children reads (#744) return folders with zeroed descendant counts: only the whole-tree
// load rolls them up, in Neo4jAnnotations.getWorkspaceContents. After such a read is merged into
// the store, this recomputes the counts the same way for every folder whose whole subtree is
// loaded. A folder with an unloaded descendant keeps the counts it has, since they can't be known
// from the store. Folders whose counts don't change keep their object identity.
export function recomputeDescendantCounts(
  root: TreeNode<WorkspaceEntry>,
  loadedNodeIds: ReadonlySet<string>,
): TreeNode<WorkspaceEntry> {
  function recompute(folder: TreeNode<WorkspaceEntry>): {
    folder: TreeNode<WorkspaceEntry>;
    isFullyLoaded: boolean;
  } {
    let isFullyLoaded = loadedNodeIds.has(folder.id);
    const children = folder.children.map((child) => {
      if (!isTreeNode(child)) {
        return child;
      }
      const result = recompute(child);
      isFullyLoaded = isFullyLoaded && result.isFullyLoaded;
      return result.folder;
    });
    const withChildren = children.every((c, i) => c === folder.children[i])
      ? folder
      : { ...folder, children };

    const { data } = folder;
    if (!isFullyLoaded || !isWorkspaceNode(data)) {
      return { folder: withChildren, isFullyLoaded };
    }
    const counts = descendantCounts(children);
    const isUnchanged = R.whereEq(counts, data);
    return {
      folder: isUnchanged
        ? withChildren
        : { ...withChildren, data: { ...data, ...counts } },
      isFullyLoaded,
    };
  }

  return recompute(root).folder;
}

export const findPath = (
  targetId: string,
  currentParents: TreeEntry<WorkspaceEntry>[],
  currentNode: TreeEntry<WorkspaceEntry>,
): TreeEntry<WorkspaceEntry>[] | null => {
  if (currentNode.id === targetId) {
    if (isTreeNode(currentNode)) {
      return R.append(currentNode, currentParents);
    } else {
      return currentParents;
    }
  }

  if (isTreeNode(currentNode)) {
    for (let i = 0; i < currentNode.children.length; i++) {
      const v = findPath(
        targetId,
        R.append(currentNode, currentParents),
        currentNode.children[i],
      );
      if (v !== null) {
        return v;
      }
    }
  }

  return null;
};

// Computes the relative path between a workspace root and a given node id.
export const displayRelativePath = (
  root: TreeNode<WorkspaceEntry>,
  nodeId: string,
): string => {
  const path = findPath(nodeId, [], root);

  if (path !== null) {
    return path.map((n) => n.name).join("/") + "/";
  }

  return "";
};

// An eager search that recursively traverses the workspace.entries file tree
// and terminates as soon as it finds the first leaf where processingStage is 'processing'.
// If there are no processing files it will have to traverse all nodes to determine this.
export function workspaceHasProcessingFiles(workspace: Workspace): boolean {
  function entriesHaveProcessingFiles(
    entries: TreeEntry<WorkspaceEntry>[],
  ): boolean {
    for (const entry of entries) {
      if (isTreeNode(entry)) {
        // Note that the below is *not* equivalent to:
        // ```
        // return entriesHaveProcessingFiles(entry.entries)
        // ```
        // because we specifically want to continue looping if it's false
        if (entriesHaveProcessingFiles(entry.children)) {
          return true;
        }
      } else if (
        isTreeLeaf(entry) &&
        isWorkspaceLeaf(entry.data) &&
        entry.data.processingStage.type === "processing"
      ) {
        return true;
      }
    }
    return false;
  }

  return entriesHaveProcessingFiles(workspace.rootNode.children);
}

export function processingStageToString(
  processingStage: ProcessingStage,
): string {
  switch (processingStage.type) {
    case "processing": {
      const description =
        processingStage.tasksRemaining === 1
          ? "1 task remaining"
          : `${processingStage.tasksRemaining} tasks remaining`;

      return `processing (${description})${processingStage.note ? ` - ${processingStage.note}` : ""}`;
    }

    case "processed":
      return "processed";

    case "failed":
      return "processed (with errors)";
  }
}

export function workspaceEntryPath(
  workspaceId: string,
  entryId?: string,
): string {
  return entryId
    ? `/workspaces/${workspaceId}/${entryId}`
    : `/workspaces/${workspaceId}`;
}

export function useWorkspaceId(): string | undefined {
  const match = useRouteMatch("/workspaces/:id");
  return (match?.params as any)?.id;
}

export function getEntryLink(workspace: Workspace, entryId: string): string {
  const entryPath = workspaceEntryPath(
    workspace.id,
    entryId === workspace.rootNode.id ? undefined : entryId,
  );
  return `${window.location.origin}${entryPath}`;
}
