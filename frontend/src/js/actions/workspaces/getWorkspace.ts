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
// Orders whole-tree fetches against changes to the workspace, without relying on the clock.
let sequence = 0;
let fetchInProgressStartedAt = 0;

// Call once a change to a workspace has been saved, before refreshing part of it (#744), and hand
// the result to supersedeWorkspaceFetchInProgress when that refresh reaches the store.
export function markWorkspaceChanged(): number {
  return ++sequence;
}

// A refresh of part of a workspace has just put newer data in the store than a whole-tree fetch
// already in flight may return: a fetch that began before the change was saved could have read the
// database without it. Drop that response, so it can't revert the change on screen, and fetch
// again. A fetch that began after the change is left alone.
export function supersedeWorkspaceFetchInProgress(
  id: string,
  changedAt: number,
) {
  if (idInProgress === id && fetchInProgressStartedAt < changedAt) {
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
      fetchInProgressStartedAt = ++sequence;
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
