import workspaces from "./workspacesReducer";
import { WorkspacesState } from "../types/redux/GiantState";
import { WorkspacesActionType } from "../types/redux/GiantActions";
import { TreeEntry, TreeLeaf, TreeNode, isTreeNode } from "../types/Tree";
import {
  Workspace,
  WorkspaceEntry,
  WorkspaceLeaf,
  WorkspaceNode,
} from "../types/Workspaces";
import { PartialUser } from "../types/User";

// --- fixtures ---

const user: PartialUser = { username: "paul", displayName: "Paul" };

const folderData: WorkspaceNode = {
  addedBy: user,
  descendantsLeafCount: 0,
  descendantsNodeCount: 0,
  descendantsProcessingTaskCount: 0,
  descendantsProcessingLeafCount: 0,
  descendantsFailedCount: 0,
};

const leafData: WorkspaceLeaf = {
  addedBy: user,
  processingStage: { type: "processed" },
  uri: "file-uri",
  mimeType: "text/plain",
};

const mkFolder = (
  id: string,
  children: TreeEntry<WorkspaceEntry>[],
): TreeNode<WorkspaceEntry> => ({ id, name: id, data: folderData, children });

const mkLeaf = (id: string): TreeLeaf<WorkspaceEntry> => ({
  id,
  name: id,
  data: leafData,
  isExpandable: false,
});

const mkWorkspace = (rootNode: TreeNode<WorkspaceEntry>): Workspace => ({
  id: "workspace-1",
  name: "workspace-1",
  isPublic: false,
  tagColor: "#dddddd",
  owner: user,
  creator: user,
  followers: [],
  rootNode,
});

const mkState = (overrides: Partial<WorkspacesState>): WorkspacesState => ({
  workspacesMetadata: [],
  isGettingWorkspace: false,
  currentWorkspace: null,
  currentWorkspaceLastRefreshedAt: new Date(),
  selectedEntries: [],
  focusedEntry: null,
  expandedNodes: [],
  entryBeingRenamed: null,
  loadedNodeIds: [],
  ...overrides,
});

// The ids in a tree, nested as the tree is, for comparing structure without the folder counts.
const shape = (entry: TreeEntry<WorkspaceEntry>): unknown =>
  isTreeNode(entry) ? { [entry.id]: entry.children.map(shape) } : entry.id;

function mergeNodes(
  state: WorkspacesState,
  ...nodes: TreeNode<WorkspaceEntry>[]
) {
  return workspaces(state, {
    type: WorkspacesActionType.WORKSPACE_MERGE_NODES,
    workspaceId: "workspace-1",
    nodes,
  });
}

describe("workspacesReducer WORKSPACE_MERGE_NODES", () => {
  test("merges the fetched node into the tree and records it as loaded", () => {
    const state = mkState({
      currentWorkspace: mkWorkspace(mkFolder("root", [mkFolder("x", [])])),
      loadedNodeIds: ["root"],
    });

    const next = mergeNodes(state, mkFolder("x", [mkLeaf("x1")]));

    const root = next.currentWorkspace?.rootNode as TreeNode<WorkspaceEntry>;
    const x = root.children[0] as TreeNode<WorkspaceEntry>;
    expect(x.children.map((c) => c.id)).toStrictEqual(["x1"]);
    expect(next.loadedNodeIds).toStrictEqual(["root", "x"]);
  });

  test("does not duplicate an id already recorded as loaded", () => {
    const state = mkState({
      currentWorkspace: mkWorkspace(mkFolder("root", [mkFolder("x", [])])),
      loadedNodeIds: ["root", "x"],
    });

    const next = mergeNodes(state, mkFolder("x", [mkLeaf("x1")]));

    expect(next.loadedNodeIds).toStrictEqual(["root", "x"]);
  });

  // What the server returns for a folder with more children than its limit (#744 Stage 3.6).
  const mkIncompleteFolder = (
    id: string,
    children: TreeEntry<WorkspaceEntry>[],
    childCount: number,
  ): TreeNode<WorkspaceEntry> => ({
    ...mkFolder(id, children),
    data: { ...folderData, childCount, childrenComplete: false },
  });

  test("merges an incomplete response without recording the folder as loaded", () => {
    const state = mkState({
      currentWorkspace: mkWorkspace(mkFolder("root", [mkFolder("x", [])])),
      loadedNodeIds: ["root"],
    });

    const next = mergeNodes(state, mkIncompleteFolder("x", [mkLeaf("x1")], 3));

    const root = next.currentWorkspace?.rootNode as TreeNode<WorkspaceEntry>;
    const x = root.children[0] as TreeNode<WorkspaceEntry>;
    // the children that did arrive are shown, with the true count alongside
    expect(x.children.map((c) => c.id)).toStrictEqual(["x1"]);
    expect(x.data).toMatchObject({ childCount: 3, childrenComplete: false });
    expect(next.loadedNodeIds).toStrictEqual(["root"]);
  });

  test("demotes a loaded folder that comes back incomplete, and forgets the loaded folders it cut", () => {
    // x was fully loaded, as were its sub-folders kept and cut. It has since grown past the
    // server's limit, and the refreshed list no longer reaches cut.
    const state = mkState({
      currentWorkspace: mkWorkspace(
        mkFolder("root", [
          mkFolder("x", [
            mkFolder("kept", [mkLeaf("k1")]),
            mkFolder("cut", [mkLeaf("c1")]),
          ]),
        ]),
      ),
      loadedNodeIds: ["root", "x", "kept", "cut"],
    });

    const next = mergeNodes(
      state,
      mkIncompleteFolder("x", [mkFolder("kept", [])], 5000),
    );

    const root = next.currentWorkspace?.rootNode as TreeNode<WorkspaceEntry>;
    const x = root.children[0] as TreeNode<WorkspaceEntry>;
    const kept = x.children[0] as TreeNode<WorkspaceEntry>;
    expect(x.children.map((c) => c.id)).toStrictEqual(["kept"]);
    // a loaded sub-folder that is still listed keeps its subtree
    expect(kept.children.map((c) => c.id)).toStrictEqual(["k1"]);
    expect(next.loadedNodeIds).toStrictEqual(["root", "kept"]);
  });

  test("records an incomplete folder as loaded once a complete response arrives", () => {
    const state = mkState({
      currentWorkspace: mkWorkspace(
        mkFolder("root", [mkIncompleteFolder("x", [mkLeaf("x1")], 3)]),
      ),
      loadedNodeIds: ["root"],
    });

    const next = mergeNodes(state, {
      ...mkFolder("x", [mkLeaf("x1"), mkLeaf("x2")]),
      data: { ...folderData, childCount: 2, childrenComplete: true },
    });

    expect(next.loadedNodeIds).toStrictEqual(["root", "x"]);
  });

  test("applies the rest of a batch when one of its folders is incomplete", () => {
    const state = mkState({
      currentWorkspace: mkWorkspace(
        mkFolder("root", [mkFolder("x", []), mkFolder("y", [])]),
      ),
      loadedNodeIds: ["root"],
    });

    const next = mergeNodes(
      state,
      mkIncompleteFolder("x", [mkLeaf("x1")], 3),
      mkFolder("y", [mkLeaf("y1")]),
    );

    expect(next.loadedNodeIds).toStrictEqual(["root", "y"]);
  });

  test("forgets loaded folders that drop out of the tree, with their descendants", () => {
    // x and its sub-folder y were both expanded; x is then moved or deleted elsewhere, so the
    // refreshed root no longer lists it. Neither id may stay recorded as loaded: if x came back
    // as an unfetched placeholder it would otherwise render empty and never refetch.
    const state = mkState({
      currentWorkspace: mkWorkspace(
        mkFolder("root", [
          mkFolder("x", [mkFolder("y", [mkLeaf("y1")])]),
          mkFolder("z", [mkLeaf("z1")]),
        ]),
      ),
      loadedNodeIds: ["root", "x", "y", "z"],
    });

    const next = mergeNodes(state, mkFolder("root", [mkFolder("z", [])]));

    expect(next.loadedNodeIds).toStrictEqual(["root", "z"]);
    // z was loaded and is still listed, so its subtree is kept
    const root = next.currentWorkspace?.rootNode as TreeNode<WorkspaceEntry>;
    const z = root.children[0] as TreeNode<WorkspaceEntry>;
    expect(z.children.map((c) => c.id)).toStrictEqual(["z1"]);
  });

  test.each(["source", "destination"])(
    "keeps a moved folder loaded with its subtree when %s arrives first",
    (first) => {
      const nested = mkFolder("nested", [mkLeaf("file")]);
      const source = mkFolder("source", [mkFolder("moved", [nested])]);
      const destination = mkFolder("destination", []);
      const state = mkState({
        currentWorkspace: mkWorkspace(mkFolder("root", [source, destination])),
        loadedNodeIds: ["root", "source", "destination", "moved", "nested"],
      });

      const freshSource = mkFolder("source", []);
      const freshDestination = mkFolder("destination", [mkFolder("moved", [])]);
      const nodes =
        first === "source"
          ? [freshSource, freshDestination]
          : [freshDestination, freshSource];
      const next = mergeNodes(state, ...nodes);

      expect(next.currentWorkspace?.rootNode.children.map(shape)).toEqual([
        { source: [] },
        { destination: [{ moved: [{ nested: ["file"] }] }] },
      ]);
      expect(next.loadedNodeIds).toEqual(state.loadedNodeIds);
    },
  );

  // The children reads return every folder with zeroed counts (#744 Stage 4).
  test("recomputes folder counts up to the root after a merge", () => {
    const state = mkState({
      currentWorkspace: mkWorkspace(
        mkFolder("root", [
          mkFolder("x", [mkFolder("y", [mkLeaf("y1"), mkLeaf("y2")])]),
        ]),
      ),
      loadedNodeIds: ["root", "x", "y"],
    });

    const next = mergeNodes(
      state,
      mkFolder("x", [mkFolder("y", []), mkLeaf("x1")]),
    );

    const root = next.currentWorkspace?.rootNode as TreeNode<WorkspaceEntry>;
    const x = root.children[0] as TreeNode<WorkspaceEntry>;
    const y = x.children[0] as TreeNode<WorkspaceEntry>;
    expect(y.data).toMatchObject({ descendantsLeafCount: 2 });
    expect(x.data).toMatchObject({
      descendantsLeafCount: 3,
      descendantsNodeCount: 1,
    });
    expect(root.data).toMatchObject({
      descendantsLeafCount: 3,
      descendantsNodeCount: 2,
    });
  });

  // An in-progress capture's stand-in folder exists only in the response (#744 Stage 4a).
  test("takes a child folder marked complete as delivered, and records it as loaded", () => {
    const mkStandIn = (children: TreeEntry<WorkspaceEntry>[]) => ({
      ...mkFolder("RemoteIngest/1", children),
      data: {
        ...folderData,
        childCount: children.length,
        childrenComplete: true,
      },
    });
    const state = mkState({
      currentWorkspace: mkWorkspace(
        mkFolder("root", [mkStandIn([mkLeaf("task1"), mkLeaf("task2")])]),
      ),
      loadedNodeIds: ["root", "RemoteIngest/1"],
    });

    const next = mergeNodes(
      state,
      mkFolder("root", [mkStandIn([mkLeaf("task2")])]),
    );

    expect(next.currentWorkspace?.rootNode.children.map(shape)).toEqual([
      { "RemoteIngest/1": ["task2"] },
    ]);
    expect(next.loadedNodeIds).toStrictEqual(["root", "RemoteIngest/1"]);

    const fromEmpty = mergeNodes(
      mkState({
        currentWorkspace: mkWorkspace(mkFolder("root", [])),
        loadedNodeIds: ["root"],
      }),
      mkFolder("root", [mkStandIn([mkLeaf("task1")])]),
    );
    expect(fromEmpty.loadedNodeIds).toStrictEqual(["root", "RemoteIngest/1"]);
  });

  test("is a no-op when the fetched node is no longer in the tree", () => {
    const state = mkState({
      currentWorkspace: mkWorkspace(mkFolder("root", [])),
      loadedNodeIds: ["root"],
    });

    const next = mergeNodes(state, mkFolder("gone", [mkLeaf("g1")]));

    expect(next).toBe(state);
  });

  test("is a no-op when no workspace is loaded", () => {
    const state = mkState({});

    const next = mergeNodes(state, mkFolder("x", []));

    expect(next).toBe(state);
  });

  test("ignores another workspace's response even if the folder id matches", () => {
    const state = mkState({
      currentWorkspace: mkWorkspace(mkFolder("root", [mkFolder("moved", [])])),
      loadedNodeIds: ["root"],
    });

    const next = workspaces(state, {
      type: WorkspacesActionType.WORKSPACE_MERGE_NODES,
      workspaceId: "old-workspace",
      nodes: [mkFolder("moved", [mkLeaf("old")])],
    });

    expect(next).toBe(state);
  });
});

describe("workspacesReducer WORKSPACE_METADATA_RECEIVE", () => {
  const metadata = {
    id: "workspace-1",
    name: "renamed",
    isPublic: true,
    tagColor: "#dddddd",
    owner: user,
    creator: user,
    followers: [user],
  };

  test("updates the workspace's details and its root folder's name, keeping the tree", () => {
    const x = mkFolder("x", [mkLeaf("x1")]);
    const state = mkState({
      currentWorkspace: mkWorkspace(mkFolder("root", [x])),
      loadedNodeIds: ["root", "x"],
    });

    const next = workspaces(state, {
      type: WorkspacesActionType.WORKSPACE_METADATA_RECEIVE,
      metadata,
    });

    expect(next.currentWorkspace).toMatchObject({
      name: "renamed",
      isPublic: true,
      followers: [user],
    });
    expect(next.currentWorkspace?.rootNode.name).toBe("renamed");
    expect(next.currentWorkspace?.rootNode.children[0]).toBe(x);
    expect(next.loadedNodeIds).toBe(state.loadedNodeIds);
  });

  test("ignores the details of a workspace that is not the one on screen", () => {
    const state = mkState({
      currentWorkspace: mkWorkspace(mkFolder("root", [])),
    });

    const next = workspaces(state, {
      type: WorkspacesActionType.WORKSPACE_METADATA_RECEIVE,
      metadata: { ...metadata, id: "another-workspace" },
    });

    expect(next).toBe(state);
  });
});

// --- lazy loading (#744): loadedNodeIds on a full receive ---

describe("workspacesReducer WORKSPACE_GET_RECEIVE", () => {
  test("marks every folder of an eagerly-received tree as loaded", () => {
    const workspace = mkWorkspace(
      mkFolder("root", [mkFolder("a", [mkFolder("b", []), mkLeaf("l")])]),
    );

    const next = workspaces(mkState({}), {
      type: WorkspacesActionType.WORKSPACE_GET_RECEIVE,
      workspace,
    });

    expect([...next.loadedNodeIds].sort()).toStrictEqual(["a", "b", "root"]);
  });

  test("clears loadedNodeIds when the workspace is cleared", () => {
    const state = mkState({ loadedNodeIds: ["root", "a"] });

    const next = workspaces(state, {
      type: WorkspacesActionType.WORKSPACE_GET_RECEIVE,
      workspace: null,
    });

    expect(next.loadedNodeIds).toStrictEqual([]);
  });
});
