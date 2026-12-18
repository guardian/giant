import { TreeEntry, TreeNode } from "./Tree";
import { PartialUser } from "./User";
import { ProcessingStage } from "./Resource";

export interface BaseWorkspaceEntry {
  addedBy: PartialUser;
  addedOn?: number;
  maybeParentId?: string;
  maybeCapturedFromURL?: string;
}

export interface WorkspaceNode extends BaseWorkspaceEntry {
  descendantsLeafCount: number;
  descendantsNodeCount: number;
  descendantsProcessingTaskCount: number;
  descendantsProcessingLeafCount: number;
  descendantsFailedCount: number;
  // Set only on a folder fetched through the bounded lazy-loading reads (#744 Stage 3.6).
  // childCount is the folder's true number of direct children. childrenComplete is false when the
  // server cut the list at its limit, so `children` holds only some of them. Both are absent on
  // the eager whole-tree load, which is always complete.
  childCount?: number;
  childrenComplete?: boolean;
}

export interface WorkspaceLeaf extends BaseWorkspaceEntry {
  processingStage: ProcessingStage;
  uri: string;
  mimeType: string;
  size?: number;
}

export type WorkspaceEntry = WorkspaceNode | WorkspaceLeaf;

export function isWorkspaceLeaf(
  workspaceEntry: WorkspaceEntry,
): workspaceEntry is WorkspaceLeaf {
  return (workspaceEntry as WorkspaceLeaf).uri !== undefined;
}

export function isWorkspaceNode(
  workspaceEntry: WorkspaceEntry,
): workspaceEntry is WorkspaceNode {
  return !isWorkspaceLeaf(workspaceEntry);
}

export type WorkspaceMetadata = {
  id: string;
  name: string;
  isPublic: boolean;
  tagColor: string;
  owner: PartialUser;
  creator: PartialUser;
  followers: PartialUser[];
  nodeCount?: number;
};

export type WorkspaceContents = {
  rootNode: TreeNode<WorkspaceEntry>;
};

export type Workspace = WorkspaceMetadata & WorkspaceContents;

export type FocusedWorkspace = {
  workspace: WorkspaceMetadata;
  entry?: TreeEntry<WorkspaceEntry>;
};
