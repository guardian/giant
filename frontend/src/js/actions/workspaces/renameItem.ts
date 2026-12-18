import { renameItem as renameItemApi } from "../../services/WorkspaceApi";
import { findParentNode } from "../../util/workspaceUtils";
import { refreshWorkspaceFolders } from "./refreshWorkspaceFolders";
import { ThunkAction } from "redux-thunk";
import { GiantState } from "../../types/redux/GiantState";
import {
  AppAction,
  AppActionType,
  WorkspacesAction,
} from "../../types/redux/GiantActions";

export function renameItem(
  workspaceId: string,
  itemId: string,
  name: string,
): ThunkAction<void, GiantState, null, WorkspacesAction | AppAction> {
  return (dispatch, getState) => {
    return renameItemApi(workspaceId, itemId, name)
      .then(() => {
        // A rename changes one row of the item's parent folder, so refresh that folder only.
        const root = getState().workspaces.currentWorkspace?.rootNode;
        const parent = root && findParentNode(root, itemId);
        return dispatch(
          refreshWorkspaceFolders(workspaceId, parent ? [parent.id] : []),
        );
      })
      .catch((error) => dispatch(errorRenamingItem(error)));
  };
}

function errorRenamingItem(error: Error): AppAction {
  return {
    type: AppActionType.APP_SHOW_ERROR,
    message: "Failed to rename item",
    error: error,
  };
}
