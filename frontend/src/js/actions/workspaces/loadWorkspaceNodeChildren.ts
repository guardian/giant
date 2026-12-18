import { getWorkspaceNodeChildren as getWorkspaceNodeChildrenApi } from "../../services/WorkspaceApi";
import { ThunkAction } from "redux-thunk";
import {
  AppAction,
  AppActionType,
  WorkspacesAction,
  WorkspacesActionType,
} from "../../types/redux/GiantActions";
import { GiantState } from "../../types/redux/GiantState";
import { isTreeNode } from "../../types/Tree";
import { supersedeWorkspaceFetchInProgress } from "./getWorkspace";

const pendingRefreshes = new Map<string, Promise<void>>();

// Fetch one folder on expand, or all affected parents together after a mutation (#744).
export function loadWorkspaceNodeChildren(
  workspaceId: string,
  folders: readonly { id: string; name: string }[],
): ThunkAction<Promise<void>, GiantState, null, WorkspacesAction | AppAction> {
  return (dispatch, getState) => {
    const refresh = async () => {
      const nodes = await Promise.all(
        folders.map(({ id, name }) =>
          getWorkspaceNodeChildrenApi(workspaceId, id)
            .then((node) => {
              if (!node || !isTreeNode(node) || node.id !== id) {
                throw new Error(`Expected children for workspace folder ${id}`);
              }
              return node;
            })
            .catch((error: unknown) => {
              dispatch({
                type: AppActionType.APP_SHOW_ERROR,
                message: `Failed to load the contents of folder "${name}"`,
                error,
              });
              return null;
            }),
        ),
      );
      if (nodes.length > 0 && nodes.every((node) => node !== null)) {
        dispatch({
          type: WorkspacesActionType.WORKSPACE_MERGE_NODES,
          workspaceId,
          nodes,
        });
        // Only when the merge had a tree to land in. While a workspace is still loading, the
        // whole-tree fetch in flight is what will show it, and dropping that would load it twice.
        if (getState().workspaces.currentWorkspace?.id === workspaceId) {
          supersedeWorkspaceFetchInProgress(workspaceId);
        }
      }
    };

    // Keep batches in request order, including ones that only overlap on one parent.
    const previous = pendingRefreshes.get(workspaceId);
    const operation = previous ? previous.then(refresh, refresh) : refresh();
    pendingRefreshes.set(workspaceId, operation);
    return operation.finally(() => {
      if (pendingRefreshes.get(workspaceId) === operation) {
        pendingRefreshes.delete(workspaceId);
      }
    });
  };
}
