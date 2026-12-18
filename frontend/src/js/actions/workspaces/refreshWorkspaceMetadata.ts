import { getWorkspaceMetadata } from "../../services/WorkspaceApi";
import { ThunkAction } from "redux-thunk";
import {
  AppAction,
  AppActionType,
  WorkspacesAction,
  WorkspacesActionType,
} from "../../types/redux/GiantActions";
import { GiantState } from "../../types/redux/GiantState";
import {
  markWorkspaceChanged,
  supersedeWorkspaceFetchInProgress,
} from "./getWorkspace";

// After a change to a workspace's name, sharing or ownership, refresh those details on the
// workspace on screen without reloading its tree (#744 Stage 4).
export function refreshWorkspaceMetadata(
  id: string,
): ThunkAction<Promise<void>, GiantState, null, WorkspacesAction | AppAction> {
  return async (dispatch) => {
    const requestedAt = markWorkspaceChanged();
    try {
      const metadata = await getWorkspaceMetadata(id);
      dispatch({
        type: WorkspacesActionType.WORKSPACE_METADATA_RECEIVE,
        metadata,
      });
      supersedeWorkspaceFetchInProgress(id, requestedAt);
    } catch (error) {
      dispatch({
        type: AppActionType.APP_SHOW_ERROR,
        message: "Failed to get workspace " + id,
        error,
      });
    }
  };
}
