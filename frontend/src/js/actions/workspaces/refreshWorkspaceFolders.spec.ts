import {
  addFolderToWorkspace as addFolderToWorkspaceApi,
  deleteItem as deleteItemApi,
  deleteResourceFromWorkspace as deleteResourceFromWorkspaceApi,
  getWorkspace as getWorkspaceApi,
  getWorkspaceMetadata,
  getWorkspaceNodeChildren,
  renameItem as renameItemApi,
  updateWorkspaceName,
  getWorkspacesMetadata as getWorkspacesMetadataApi,
} from "../../services/WorkspaceApi";
import workspaces from "../../reducers/workspacesReducer";
import { TreeEntry, TreeNode, isTreeNode } from "../../types/Tree";
import {
  Workspace,
  WorkspaceEntry,
  WorkspaceNode,
} from "../../types/Workspaces";
import { GiantState, WorkspacesState } from "../../types/redux/GiantState";
import { reprocessBlob as reprocessBlobApi } from "../../services/BlobApi";
import { addFolderToWorkspace } from "./addFolderToWorkspace";
import { deleteItem } from "./deleteItem";
import { deleteResourceFromWorkspace } from "./deleteResourceFromWorkspace";
import { getWorkspace } from "./getWorkspace";
import { reprocessBlob } from "./reprocessBlob";
import { refreshWorkspaceFolders } from "./refreshWorkspaceFolders";
import { renameItem } from "./renameItem";
import { renameWorkspace } from "./renameWorkspace";

vi.mock("../../services/WorkspaceApi");
vi.mock("../../services/BlobApi");

const fetchWorkspace = vi.mocked(getWorkspaceApi);
const fetchChildren = vi.mocked(getWorkspaceNodeChildren);
const fetchMetadata = vi.mocked(getWorkspaceMetadata);

const user = { username: "paul", displayName: "Paul" };
const folderData: WorkspaceNode = {
  addedBy: user,
  descendantsLeafCount: 0,
  descendantsNodeCount: 0,
  descendantsProcessingTaskCount: 0,
  descendantsProcessingLeafCount: 0,
  descendantsFailedCount: 0,
};
const folder = (
  id: string,
  children: TreeEntry<WorkspaceEntry>[] = [],
  data: Partial<WorkspaceNode> = {},
): TreeNode<WorkspaceEntry> => ({
  id,
  name: id,
  children,
  data: { ...folderData, ...data },
});
const file = (
  id: string,
  name = id,
  uri = `uri-${id}`,
): TreeEntry<WorkspaceEntry> => ({
  id,
  name,
  isExpandable: false,
  data: {
    addedBy: user,
    processingStage: { type: "processed" },
    uri,
    mimeType: "text/plain",
  },
});
const workspace = (rootNode: TreeNode<WorkspaceEntry>): Workspace => ({
  id: "workspace",
  name: "workspace",
  isPublic: false,
  tagColor: "#dddddd",
  owner: user,
  creator: user,
  followers: [],
  rootNode,
});

const shape = (entry: TreeEntry<WorkspaceEntry>): unknown =>
  isTreeNode(entry) ? { [entry.id]: entry.children.map(shape) } : entry.name;

// A store holding only the workspaces reducer, with the whole tree loaded as the eager load leaves it.
function storeWith(rootNode: TreeNode<WorkspaceEntry>) {
  let state: WorkspacesState = workspaces(undefined, {
    type: "WORKSPACE_GET_RECEIVE",
    workspace: workspace(rootNode),
  } as never);
  const getState = () => ({ workspaces: state }) as GiantState;
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const dispatch = (action: any): any => {
    if (typeof action === "function") {
      return action(dispatch, getState, null);
    }
    state = workspaces(state, action);
    return action;
  };
  const tree = () => shape(getState().workspaces.currentWorkspace!.rootNode);
  const loadedNodeIds = () => getState().workspaces.loadedNodeIds;
  return { dispatch, getState, tree, loadedNodeIds };
}

beforeEach(() => {
  vi.resetAllMocks();
});

// The whole-workspace loader tracks its fetch in flight in module state: let it finish.
afterEach(() => new Promise((resolve) => setTimeout(resolve)));

describe("refreshWorkspaceFolders", () => {
  test("refreshes only the given folder while the tree stays fully loaded", async () => {
    const { dispatch, tree } = storeWith(
      folder("root", [folder("x", [folder("y", [file("y1")]), file("x1")])]),
    );
    fetchChildren.mockResolvedValue(
      folder("x", [folder("y"), file("x1", "renamed")]),
    );

    await dispatch(refreshWorkspaceFolders("workspace", ["x"]));

    expect(fetchChildren.mock.calls).toEqual([["workspace", "x"]]);
    expect(fetchWorkspace).not.toHaveBeenCalled();
    expect(tree()).toEqual({ root: [{ x: [{ y: ["y1"] }, "renamed"] }] });
  });

  test.each([
    ["a folder is not in the store", "workspace", ["x", "unknown"]],
    ["there is no folder to refresh", "workspace", []],
    ["the workspace is not the one on screen", "another-workspace", ["x"]],
  ])("reloads the whole workspace when %s", async (_, workspaceId, ids) => {
    const { dispatch } = storeWith(folder("root", [folder("x")]));
    fetchWorkspace.mockResolvedValue(workspace(folder("root")));

    await dispatch(refreshWorkspaceFolders(workspaceId, ids));

    expect(fetchChildren).not.toHaveBeenCalled();
    expect(fetchWorkspace.mock.calls).toEqual([[workspaceId]]);
  });

  test("reloads the whole workspace when the refresh brings in a folder of unknown contents", async () => {
    const { dispatch, tree } = storeWith(folder("root", [folder("x")]));
    fetchChildren.mockResolvedValue(folder("x", [folder("uploaded")]));
    fetchWorkspace.mockResolvedValue(
      workspace(
        folder("root", [folder("x", [folder("uploaded", [file("f")])])]),
      ),
    );

    await dispatch(refreshWorkspaceFolders("workspace", ["x"]));
    await vi.waitFor(() =>
      expect(tree()).toEqual({ root: [{ x: [{ uploaded: ["f"] }] }] }),
    );

    expect(fetchWorkspace.mock.calls).toEqual([["workspace"]]);
  });

  test("reloads the whole workspace when the server cut the response at its limit", async () => {
    const { dispatch } = storeWith(folder("root", [folder("x", [file("x1")])]));
    fetchChildren.mockResolvedValue(
      folder("x", [file("x1")], { childCount: 2, childrenComplete: false }),
    );
    fetchWorkspace.mockResolvedValue(
      workspace(folder("root", [folder("x", [file("x1"), file("x2")])])),
    );

    await dispatch(refreshWorkspaceFolders("workspace", ["x"]));

    expect(fetchWorkspace.mock.calls).toEqual([["workspace"]]);
  });

  test("a whole-workspace fetch in flight when a refresh lands is dropped and repeated", async () => {
    const { dispatch, tree } = storeWith(folder("root", [file("f", "old")]));
    const stale = Promise.withResolvers<Workspace>();
    const fresh = Promise.withResolvers<Workspace>();
    fetchWorkspace
      .mockReturnValueOnce(stale.promise)
      .mockReturnValueOnce(fresh.promise);
    fetchChildren.mockResolvedValue(folder("root", [file("f", "new")]));

    // the poll reads the database, then the user's rename is written and its refresh lands
    const poll = dispatch(getWorkspace("workspace"));
    await dispatch(refreshWorkspaceFolders("workspace", ["root"]));
    expect(tree()).toEqual({ root: ["new"] });

    stale.resolve(workspace(folder("root", [file("f", "old")])));
    await vi.waitFor(() => expect(fetchWorkspace).toHaveBeenCalledTimes(2));
    expect(tree()).toEqual({ root: ["new"] });

    fresh.resolve(workspace(folder("root", [file("f", "new"), file("g")])));
    await poll;
    expect(tree()).toEqual({ root: ["new", "g"] });
  });

  test("a whole-workspace fetch that began after the refresh was requested is left alone", async () => {
    const { dispatch, tree } = storeWith(folder("root", [file("f")]));
    const children = Promise.withResolvers<TreeNode<WorkspaceEntry>>();
    const loading = Promise.withResolvers<Workspace>();
    fetchChildren.mockReturnValueOnce(children.promise);
    fetchWorkspace.mockReturnValueOnce(loading.promise);

    const refresh = dispatch(refreshWorkspaceFolders("workspace", ["root"]));
    const load = dispatch(getWorkspace("workspace"));
    children.resolve(folder("root", [file("f")]));
    await refresh;
    loading.resolve(workspace(folder("root", [file("f"), file("g")])));
    await load;

    expect(fetchWorkspace).toHaveBeenCalledTimes(1);
    expect(tree()).toEqual({ root: ["f", "g"] });
  });
});

test("renameItem refreshes the renamed item's parent folder", async () => {
  const { dispatch, tree } = storeWith(
    folder("root", [folder("x", [file("x1")])]),
  );
  vi.mocked(renameItemApi).mockResolvedValue(new Response());
  fetchChildren.mockResolvedValue(folder("x", [file("x1", "renamed")]));

  await dispatch(renameItem("workspace", "x1", "renamed"));

  expect(fetchChildren.mock.calls).toEqual([["workspace", "x"]]);
  expect(fetchWorkspace).not.toHaveBeenCalled();
  expect(tree()).toEqual({ root: [{ x: ["renamed"] }] });
});

test("addFolderToWorkspace fetches the new folder with its parent, so it arrives loaded", async () => {
  const { dispatch, tree, loadedNodeIds } = storeWith(
    folder("root", [folder("x")]),
  );
  vi.mocked(addFolderToWorkspaceApi).mockResolvedValue({ id: "new" });
  fetchChildren.mockImplementation(async (_, id) =>
    id === "x" ? folder("x", [folder("new")]) : folder("new"),
  );

  await dispatch(addFolderToWorkspace("workspace", "x", "new"));

  expect(fetchChildren.mock.calls).toEqual([
    ["workspace", "x"],
    ["workspace", "new"],
  ]);
  expect(fetchWorkspace).not.toHaveBeenCalled();
  expect(tree()).toEqual({ root: [{ x: [{ new: [] }] }] });
  expect(loadedNodeIds()).toEqual(["root", "x", "new"]);
});

test("deleteItem refreshes the folder the item was in", async () => {
  const { dispatch, tree, loadedNodeIds } = storeWith(
    folder("root", [folder("x", [folder("y", [file("y1")]), file("x1")])]),
  );
  vi.mocked(deleteItemApi).mockResolvedValue(new Response());
  fetchChildren.mockResolvedValue(folder("x", [file("x1")]));
  const onComplete = vi.fn();

  await dispatch(deleteItem("workspace", "y", onComplete));
  await vi.waitFor(() => expect(tree()).toEqual({ root: [{ x: ["x1"] }] }));

  expect(onComplete).toHaveBeenCalledWith(true);
  expect(fetchChildren.mock.calls).toEqual([["workspace", "x"]]);
  expect(fetchWorkspace).not.toHaveBeenCalled();
  expect(loadedNodeIds()).toEqual(["root", "x"]);
});

describe("a change to a blob refreshes every folder holding it, and no other", () => {
  const storeWithBlobTwice = () =>
    storeWith(
      folder("root", [
        folder("x", [file("x1", "x1", "blob")]),
        folder("y", [file("y1", "y1", "blob")]),
        folder("z", [file("z1")]),
      ]),
    );

  test("deleteResourceFromWorkspace", async () => {
    const { dispatch, tree } = storeWithBlobTwice();
    vi.mocked(deleteResourceFromWorkspaceApi).mockResolvedValue(new Response());
    fetchChildren.mockImplementation(async (_, id) => folder(id));
    const onComplete = vi.fn();

    await dispatch(
      deleteResourceFromWorkspace("workspace", "blob", onComplete),
    );
    await vi.waitFor(() =>
      expect(tree()).toEqual({ root: [{ x: [] }, { y: [] }, { z: ["z1"] }] }),
    );

    expect(onComplete).toHaveBeenCalledWith(true);
    expect(fetchChildren.mock.calls).toEqual([
      ["workspace", "x"],
      ["workspace", "y"],
    ]);
    expect(fetchWorkspace).not.toHaveBeenCalled();
  });

  test("reprocessBlob", async () => {
    const { dispatch } = storeWithBlobTwice();
    vi.mocked(reprocessBlobApi).mockResolvedValue(true);
    fetchChildren.mockImplementation(async (_, id) =>
      folder(id, [file(`${id}1`, `${id}1`, "blob")]),
    );

    await dispatch(reprocessBlob("workspace", "blob"));

    expect(fetchChildren.mock.calls).toEqual([
      ["workspace", "x"],
      ["workspace", "y"],
    ]);
    expect(fetchWorkspace).not.toHaveBeenCalled();
  });
});

test("renameWorkspace refreshes the workspace's details without reloading its tree", async () => {
  const { dispatch, getState, tree } = storeWith(
    folder("workspace", [file("f")]),
  );
  vi.mocked(updateWorkspaceName).mockResolvedValue(new Response());
  vi.mocked(getWorkspacesMetadataApi).mockResolvedValue([]);
  fetchMetadata.mockResolvedValue({
    id: "workspace",
    name: "renamed",
    isPublic: false,
    tagColor: "#dddddd",
    owner: user,
    creator: user,
    followers: [],
  });

  await dispatch(renameWorkspace("workspace", "renamed"));
  await vi.waitFor(() =>
    expect(getState().workspaces.currentWorkspace?.name).toBe("renamed"),
  );

  expect(getState().workspaces.currentWorkspace?.rootNode.name).toBe("renamed");
  expect(tree()).toEqual({ workspace: ["f"] });
  expect(fetchMetadata.mock.calls).toEqual([["workspace"]]);
  expect(fetchWorkspace).not.toHaveBeenCalled();
});
