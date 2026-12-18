import { TreeNode } from "../types/Tree";
import {
  WorkspacesAction,
  WorkspacesActionType,
} from "../types/redux/GiantActions";
import { WorkspacesState } from "../types/redux/GiantState";
import { WorkspaceEntry, isWorkspaceNode } from "../types/Workspaces";
import { collectNodeIds, mergeFetchedNodes } from "../util/treeUtils";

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
      const rootNode = mergeFetchedNodes(
        state.currentWorkspace.rootNode,
        action.nodes,
        state.loadedNodeIds,
      );
      if (rootNode === state.currentWorkspace.rootNode) {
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
      const folderIdsInTree = new Set(collectNodeIds(rootNode));
      const loadedNodeIds = [
        ...new Set([
          ...state.loadedNodeIds,
          ...action.nodes.map(({ id }) => id),
        ]),
      ].filter((id) => folderIdsInTree.has(id) && !incompleteIds.has(id));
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
