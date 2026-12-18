import { ThunkAction } from "redux-thunk";
import { AppAction, WorkspacesAction } from "../../types/redux/GiantActions";
import { GiantState } from "../../types/redux/GiantState";
import { collectNodeIds } from "../../util/treeUtils";
import { findNodeById, findParentNodesOfBlob } from "../../util/workspaceUtils";
import { getWorkspace } from "./getWorkspace";
import { loadWorkspaceNodeChildren } from "./loadWorkspaceNodeChildren";

// After a mutation, refresh only the folders it changed, in place of reloading the whole
// workspace (#744 Stage 4).
//
// Until lazy loading is switched on (Stage 5) the tree in the store must stay fully loaded: exports
// and reprocessing read it, and nothing yet fetches a folder when it is expanded. So this falls
// back to the whole-workspace reload whenever the refresh can't keep it that way:
//  - a folder to refresh isn't in the store (or the workspace isn't the one on screen);
//  - the refresh leaves a folder unloaded, because the server cut a response at its limit or the
//    response holds a new folder whose contents aren't known.
//
// A folder the mutation itself just created is not in the store yet. Pass it as `createdFolders`
// and it is fetched in the same batch as its parent, so it arrives loaded.
export function refreshWorkspaceFolders(
  workspaceId: string,
  folderIds: readonly string[],
  createdFolders: readonly { id: string; name: string }[] = [],
): ThunkAction<Promise<void>, GiantState, null, WorkspacesAction | AppAction> {
  return async (dispatch, getState) => {
    const workspace = getState().workspaces.currentWorkspace;
    const folders =
      workspace?.id === workspaceId
        ? folderIds.flatMap((id) => findNodeById(workspace.rootNode, id) ?? [])
        : [];
    if (folders.length === 0 || folders.length < folderIds.length) {
      dispatch(getWorkspace(workspaceId));
      return;
    }

    await dispatch(
      loadWorkspaceNodeChildren(workspaceId, [...folders, ...createdFolders]),
    );

    const { currentWorkspace, loadedNodeIds } = getState().workspaces;
    if (currentWorkspace?.id === workspaceId) {
      const loaded = new Set(loadedNodeIds);
      const isFullyLoaded = collectNodeIds(currentWorkspace.rootNode).every(
        (id) => loaded.has(id),
      );
      if (!isFullyLoaded) {
        dispatch(getWorkspace(workspaceId));
      }
    }
  };
}

// Refresh every folder that directly holds a file with this blob URI, after a change to the blob.
export function refreshParentsOfBlob(
  workspaceId: string,
  blobUri: string,
): ThunkAction<Promise<void>, GiantState, null, WorkspacesAction | AppAction> {
  return (dispatch, getState) => {
    const root = getState().workspaces.currentWorkspace?.rootNode;
    const parents = root ? findParentNodesOfBlob(root, blobUri) : [];
    return dispatch(
      refreshWorkspaceFolders(
        workspaceId,
        parents.map(({ id }) => id),
      ),
    );
  };
}
