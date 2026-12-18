import {
  WorkspacesAction,
  WorkspacesActionType,
} from "../types/redux/GiantActions";
import { WorkspacesState } from "../types/redux/GiantState";
import { WorkspaceEntry, isWorkspaceNode } from "../types/Workspaces";
import { TreeNode, isTreeNode } from "../types/Tree";
import { collectNodeIds, mergeFetchedNodes } from "../util/treeUtils";
import { recomputeDescendantCounts } from "../util/workspaceUtils";

export default function workspaces(
  state: WorkspacesState = {
    workspacesMetadata: [],
    isGettingWorkspace: false,
    currentWorkspace: null,
    currentWorkspaceLastRefreshedAt: new Date(),
    selectedEntries: [],
    focusedEntry: null,
    expandedNodes: [],
    entryBeingRenamed: null,
    loadedNodeIds: [],
  },
  action: WorkspacesAction,
): WorkspacesState {
  switch (action.type) {
    case WorkspacesActionType.WORKSPACES_METADATA_GET_RECEIVE:
      return { ...state, workspacesMetadata: action.workspacesMetadata };

    case WorkspacesActionType.WORKSPACE_GET_START:
      return { ...state, isGettingWorkspace: true };

    case WorkspacesActionType.WORKSPACE_GET_RECEIVE: {
      return {
        ...state,
        currentWorkspace: action.workspace,
        isGettingWorkspace: false,
        currentWorkspaceLastRefreshedAt: new Date(),
        // The eager load returns the whole tree, so every folder is loaded. Lazy loading
        // (Stage 5) will instead record only the levels it has actually fetched.
        loadedNodeIds: action.workspace
          ? collectNodeIds(action.workspace.rootNode)
          : [],
      };
    }

    case WorkspacesActionType.WORKSPACE_METADATA_RECEIVE: {
      const { currentWorkspace } = state;
      if (currentWorkspace?.id !== action.metadata.id) {
        return state;
      }
      // Renaming a workspace also renames its root folder on the server.
      const rootNode =
        currentWorkspace.rootNode.name === action.metadata.name
          ? currentWorkspace.rootNode
          : { ...currentWorkspace.rootNode, name: action.metadata.name };
      return {
        ...state,
        currentWorkspace: { ...currentWorkspace, ...action.metadata, rootNode },
      };
    }

    case WorkspacesActionType.SET_SELECTED_ENTRIES:
      return { ...state, selectedEntries: action.entries };

    case WorkspacesActionType.SET_FOCUSED_ENTRY:
      return { ...state, focusedEntry: action.entry };

    case WorkspacesActionType.SET_ENTRY_BEING_RENAMED:
      return { ...state, entryBeingRenamed: action.entry };

    case WorkspacesActionType.SET_NODE_AS_EXPANDED:
      return { ...state, expandedNodes: [...state.expandedNodes, action.node] };

    case WorkspacesActionType.SET_NODES_AS_EXPANDED:
      return {
        ...state,
        expandedNodes: [...state.expandedNodes, ...action.entries],
      };

    case WorkspacesActionType.SET_NODE_AS_COLLAPSED:
      // remove node from array
      return {
        ...state,
        expandedNodes: state.expandedNodes.reduce(
          (acc: TreeNode<WorkspaceEntry>[], node: TreeNode<WorkspaceEntry>) =>
            node.id === action.node.id ? [...acc] : [...acc, node],
          [],
        ),
      };

    case WorkspacesActionType.WORKSPACE_MERGE_NODES: {
      if (state.currentWorkspace?.id !== action.workspaceId) {
        return state;
      }
      // A child folder marked complete arrived with its children: the stand-in folder of an
      // in-progress capture (Stage 4a), which exists only in the response. Take those children as
      // delivered and not the ones in the store, and count the folder as loaded.
      const deliveredIds = new Set(
        action.nodes
          .flatMap(({ children }) => children)
          .filter(
            (child) =>
              isTreeNode(child) &&
              isWorkspaceNode(child.data) &&
              child.data.childrenComplete === true,
          )
          .map(({ id }) => id),
      );
      const mergedRootNode = mergeFetchedNodes(
        state.currentWorkspace.rootNode,
        action.nodes,
        state.loadedNodeIds.filter((id) => !deliveredIds.has(id)),
      );
      if (mergedRootNode === state.currentWorkspace.rootNode) {
        return state;
      }
      // A response the server cut at its limit is merged, but its folder is not loaded: only some
      // of its children are here. That also demotes a folder that was loaded and has since grown
      // past the limit, so the store never claims a child list is complete when it is not.
      const incompleteIds = new Set(
        action.nodes
          .filter(
            ({ data }) =>
              isWorkspaceNode(data) && data.childrenComplete === false,
          )
          .map(({ id }) => id),
      );
      // Prune after the whole batch: a folder may disappear from one parent but survive under another.
      const folderIdsInTree = new Set(collectNodeIds(mergedRootNode));
      const loadedNodeIds = [
        ...new Set([
          ...state.loadedNodeIds,
          ...action.nodes.map(({ id }) => id),
          ...deliveredIds,
        ]),
      ].filter((id) => folderIdsInTree.has(id) && !incompleteIds.has(id));
      // The children reads don't roll up folder counts, so do it here for what is fully loaded.
      const rootNode = recomputeDescendantCounts(
        mergedRootNode,
        new Set(loadedNodeIds),
      );
      return {
        ...state,
        currentWorkspace: { ...state.currentWorkspace, rootNode },
        loadedNodeIds,
      };
    }

    default:
      return state;
  }
}
