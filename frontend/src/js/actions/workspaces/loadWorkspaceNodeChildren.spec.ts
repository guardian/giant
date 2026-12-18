import { getWorkspaceNodeChildren } from "../../services/WorkspaceApi";
import { TreeNode } from "../../types/Tree";
import { WorkspaceEntry } from "../../types/Workspaces";
import {
  AppActionType,
  WorkspacesActionType,
} from "../../types/redux/GiantActions";
import { GiantState } from "../../types/redux/GiantState";
import { loadWorkspaceNodeChildren } from "./loadWorkspaceNodeChildren";

vi.mock("../../services/WorkspaceApi");

const fetchChildren = vi.mocked(getWorkspaceNodeChildren);

function folder(id: string): TreeNode<WorkspaceEntry> {
  return {
    id,
    name: id,
    children: [],
    data: {
      addedBy: { username: "paul", displayName: "Paul" },
      descendantsLeafCount: 0,
      descendantsNodeCount: 0,
      descendantsProcessingTaskCount: 0,
      descendantsProcessingLeafCount: 0,
      descendantsFailedCount: 0,
    },
  };
}

beforeEach(() => {
  fetchChildren.mockReset();
});

test("queues overlapping refreshes and dispatches both parents in a single action", async () => {
  const dispatch = vi.fn();
  const getState = vi.fn(
    () => ({ workspaces: { currentWorkspace: null } }) as GiantState,
  );
  const older = Promise.withResolvers<TreeNode<WorkspaceEntry>>();
  const source = Promise.withResolvers<TreeNode<WorkspaceEntry>>();
  const destination = Promise.withResolvers<TreeNode<WorkspaceEntry>>();
  fetchChildren
    .mockReturnValueOnce(older.promise)
    .mockReturnValueOnce(source.promise)
    .mockReturnValueOnce(destination.promise);

  const olderRefresh = loadWorkspaceNodeChildren("workspace", [
    folder("source"),
  ])(dispatch, getState, null);
  const newerRefresh = loadWorkspaceNodeChildren("workspace", [
    folder("source"),
    folder("destination"),
  ])(dispatch, getState, null);
  expect(fetchChildren).toHaveBeenCalledTimes(1);

  older.resolve(folder("source"));
  await olderRefresh;
  expect(fetchChildren.mock.calls).toEqual([
    ["workspace", "source"],
    ["workspace", "source"],
    ["workspace", "destination"],
  ]);
  expect(dispatch).toHaveBeenCalledTimes(1);

  destination.resolve(folder("destination"));
  await destination.promise;
  expect(dispatch).toHaveBeenCalledTimes(1);
  source.resolve(folder("source"));
  await newerRefresh;

  expect(dispatch).toHaveBeenCalledTimes(2);
  expect(dispatch).toHaveBeenLastCalledWith({
    type: WorkspacesActionType.WORKSPACE_MERGE_NODES,
    workspaceId: "workspace",
    nodes: [folder("source"), folder("destination")],
  });
});

test("reports a failed parent fetch without committing the other parent", async () => {
  const dispatch = vi.fn();
  const error = new Error("Request failed");
  fetchChildren
    .mockResolvedValueOnce(folder("source"))
    .mockRejectedValueOnce(error);

  await loadWorkspaceNodeChildren("workspace", [
    folder("source"),
    folder("destination"),
  ])(dispatch, vi.fn<() => GiantState>(), null);

  expect(dispatch.mock.calls).toEqual([
    [
      {
        type: AppActionType.APP_SHOW_ERROR,
        message: 'Failed to load the contents of folder "destination"',
        error,
      },
    ],
  ]);
});
