import { getWorkspace as getWorkspaceApi } from "../../services/WorkspaceApi";
import { ThunkAction } from "redux-thunk";
import {
  AppAction,
  AppActionType,
  WorkspacesAction,
  WorkspacesActionType,
} from "../../types/redux/GiantActions";
import { GiantState } from "../../types/redux/GiantState";

let idInProgress: string | null = null;
let idRequestedAgainWhilstInProgress: string | null = null;
let isResponseInProgressSuperseded = false;

// A refresh of part of a workspace (#744) has just put newer data in the store than a whole-tree
// fetch already in flight will return: that fetch may have read the database before the change the
// refresh was for. Drop its response, so it can't revert the change on screen, and fetch again.
export function supersedeWorkspaceFetchInProgress(id: string) {
  if (idInProgress === id) {
    idRequestedAgainWhilstInProgress = id;
    isResponseInProgressSuperseded = true;
  }
}

export function getWorkspace(
  id: string,
  options: { shouldClearFirst?: boolean } = {},
): ThunkAction<void, GiantState, null, WorkspacesAction | AppAction> {
  return (dispatch) => {
    if (options?.shouldClearFirst) {
      dispatch({
        type: WorkspacesActionType.WORKSPACE_GET_RECEIVE,
        workspace: null,
      });
    }
    if (idInProgress === id) {
      idRequestedAgainWhilstInProgress = id;
      return Promise.resolve();
    }
    idInProgress = id;
    idRequestedAgainWhilstInProgress = null;
    const operation: () => Promise<unknown> = () => {
      isResponseInProgressSuperseded = false;
      dispatch({
        type: WorkspacesActionType.WORKSPACE_GET_START,
      });
      return getWorkspaceApi(id)
        .then((workspace) => {
          if (idInProgress === id && !isResponseInProgressSuperseded) {
            // only dispatch if still relevant
            dispatch({
              type: WorkspacesActionType.WORKSPACE_GET_RECEIVE,
              workspace,
            });
          }
        })
        .catch((error) =>
          dispatch({
            type: AppActionType.APP_SHOW_ERROR,
            message: "Failed to get workspace " + id,
            error: error,
          }),
        )
        .finally(() => {
          if (idInProgress !== id) return;

          if (
            idRequestedAgainWhilstInProgress &&
            idInProgress === idRequestedAgainWhilstInProgress
          ) {
            idRequestedAgainWhilstInProgress = null;
            return operation();
          }
          idInProgress = null;
        });
    };

    return operation();
  };
}
