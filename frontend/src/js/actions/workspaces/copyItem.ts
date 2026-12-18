import { copyItem as copyItemApi } from "../../services/WorkspaceApi";
import { ThunkAction } from "redux-thunk";
import { GiantState } from "../../types/redux/GiantState";
import { AppAction, WorkspacesAction } from "../../types/redux/GiantActions";
import { getWorkspace } from "./getWorkspace";
import { itemsFailedError } from "./itemsFailedError";

export function copyItems(
  workspaceId: string,
  itemIds: string[],
  newWorkspaceId?: string,
  newParentId?: string, // Note: not currently used but could be useful for future 'copy to folder' functionality
): ThunkAction<Promise<void>, GiantState, null, WorkspacesAction | AppAction> {
  return async (dispatch) => {
    const idsToCopy = itemIds.filter((itemId) => itemId !== newParentId);
    const results = await Promise.allSettled(
      idsToCopy.map((itemId) =>
        copyItemApi(workspaceId, itemId, newWorkspaceId, newParentId).then(
          () => {
            dispatch(getWorkspace(workspaceId));
          },
        ),
      ),
    );

    const errors = results.flatMap((result) =>
      result.status === "rejected" ? [result.reason] : [],
    );
    if (errors.length > 0) {
      dispatch(itemsFailedError("copy", errors, idsToCopy.length));
    }
  };
}
