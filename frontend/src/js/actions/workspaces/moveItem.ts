import { moveItem as moveItemApi } from "../../services/WorkspaceApi";
import { findParentNodesOf } from "../../util/workspaceUtils";
import { refreshWorkspaceFolders } from "./refreshWorkspaceFolders";
import { ThunkAction } from "redux-thunk";
import {
  AppAction,
  AppActionType,
  WorkspacesAction,
} from "../../types/redux/GiantActions";
import { GiantState } from "../../types/redux/GiantState";
import throttle from "lodash/throttle";

export function moveItems(
  workspaceId: string,
  itemIds: string[],
  newWorkspaceId?: string,
  newParentId?: string,
  onEachSettled?: () => void,
): ThunkAction<void, GiantState, null, WorkspacesAction | AppAction> {
  return async (dispatch, getState) => {
    // A move changes the folders the items leave and the one they arrive in. Find the former
    // before anything moves. The destination is only on screen when it is in this workspace.
    const root = getState().workspaces.currentWorkspace?.rootNode;
    const sourceParents = root ? findParentNodesOf(root, new Set(itemIds)) : [];
    const isWithinWorkspace = !newWorkspaceId || newWorkspaceId === workspaceId;
    const affectedFolderIds = [
      ...new Set([
        ...sourceParents.map(({ id }) => id),
        ...(isWithinWorkspace && newParentId ? [newParentId] : []),
      ]),
    ];
    const throttledCallback = throttle(
      () => {
        dispatch(refreshWorkspaceFolders(workspaceId, affectedFolderIds));
      },
      1000, // don't refresh the affected folders more than once per second
    );
    const batchSize = Math.ceil(itemIds.length / 5);

    await Promise.allSettled(
      // Create 5 batches to move items in parallel
      [0, 1, 2, 3, 4].map(async (batchIndex) => {
        const batchItemIds = itemIds.slice(
          batchIndex * batchSize,
          (batchIndex + 1) * batchSize,
        );
        for (const itemId of batchItemIds) {
          if (itemId !== newParentId) {
            await moveItemApi(workspaceId, itemId, newWorkspaceId, newParentId)
              .then(throttledCallback)
              .catch((error) => dispatch(() => errorMovingItem(error)))
              .finally(onEachSettled);
          } else if (onEachSettled) {
            onEachSettled();
          }
        }
      }),
    );
  };
}

function errorMovingItem(error: Error): AppAction {
  return {
    type: AppActionType.APP_SHOW_ERROR,
    message: "Failed to move item",
    error: error,
  };
}
