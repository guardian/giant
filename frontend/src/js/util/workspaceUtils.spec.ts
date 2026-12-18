import {
  findNodeById,
  findParentNode,
  findParentNodesOfBlob,
  recomputeDescendantCounts,
  workspaceHasProcessingFiles,
} from "./workspaceUtils";
import { TreeEntry, TreeNode } from "../types/Tree";
import { WorkspaceEntry } from "../types/Workspaces";
import { ProcessingStage } from "../types/Resource";
import {
  workspaceFlatWithOneProcessing,
  workspaceFlatWithZeroProcessing,
  workspaceWithOneProcessing,
  workspaceWithOneProcessingBottomHeavyTree,
  workspaceWithTwoProcessing,
  workspaceWithZeroProcessing,
  workspaceWithZeroProcessingBottomHeavyTree,
} from "./workspaceUtils.fixtures";
import { makeLeaf, makeNode } from "./workspaceNavigation.spec";

test("workspaceHasProcessingFiles", () => {
  expect(workspaceHasProcessingFiles(workspaceWithZeroProcessing)).toBe(false);
  expect(
    workspaceHasProcessingFiles(workspaceWithZeroProcessingBottomHeavyTree),
  ).toBe(false);
  expect(workspaceHasProcessingFiles(workspaceWithOneProcessing)).toBe(true);
  expect(
    workspaceHasProcessingFiles(workspaceWithOneProcessingBottomHeavyTree),
  ).toBe(true);
  expect(workspaceHasProcessingFiles(workspaceWithTwoProcessing)).toBe(true);

  expect(workspaceHasProcessingFiles(workspaceFlatWithZeroProcessing)).toBe(
    false,
  );
  expect(workspaceHasProcessingFiles(workspaceFlatWithOneProcessing)).toBe(
    true,
  );
});

describe("findNodeById", () => {
  test("returns the root when id matches", () => {
    const root = makeNode("root", []);
    expect(findNodeById(root, "root")).toBe(root);
  });

  test("returns undefined when not found", () => {
    const root = makeNode("root", [makeLeaf("doc.pdf", "uri-1")]);
    expect(findNodeById(root, "nonexistent")).toBeUndefined();
  });

  test("finds deeply nested node", () => {
    const deep = makeNode("deep", []);
    const root = makeNode("root", [makeNode("a", [makeNode("b", [deep])])]);
    expect(findNodeById(root, "deep")).toBe(deep);
  });
});

describe("findParentNode", () => {
  test("finds the folder holding a file or a folder, at any depth", () => {
    const b = makeNode("b", [makeLeaf("doc.pdf", "uri-1")]);
    const a = makeNode("a", [b]);
    const root = makeNode("root", [a]);

    expect(findParentNode(root, "a")).toBe(root);
    expect(findParentNode(root, "b")).toBe(a);
    expect(findParentNode(root, "doc.pdf")).toBe(b);
  });

  test("returns undefined for the root and for an unknown id", () => {
    const root = makeNode("root", [makeLeaf("doc.pdf", "uri-1")]);

    expect(findParentNode(root, "root")).toBeUndefined();
    expect(findParentNode(root, "nonexistent")).toBeUndefined();
  });
});

test("findParentNodesOfBlob finds every folder directly holding the blob", () => {
  const a = makeNode("a", [makeLeaf("copy.pdf", "uri-1")]);
  const b = makeNode("b", [makeLeaf("other.pdf", "uri-2"), a]);
  const root = makeNode("root", [makeLeaf("doc.pdf", "uri-1"), b]);

  expect(findParentNodesOfBlob(root, "uri-1")).toEqual([root, a]);
  expect(findParentNodesOfBlob(root, "uri-2")).toEqual([b]);
  expect(findParentNodesOfBlob(root, "nonexistent")).toEqual([]);
});

describe("recomputeDescendantCounts", () => {
  const leaf = (
    id: string,
    processingStage: ProcessingStage,
  ): TreeEntry<WorkspaceEntry> => {
    const entry = makeLeaf(id, `uri-${id}`);
    return { ...entry, data: { ...entry.data, processingStage } };
  };
  const child = (folder: TreeNode<WorkspaceEntry>, i: number) =>
    folder.children[i] as TreeNode<WorkspaceEntry>;

  test("rolls counts up the way the whole-tree load does", () => {
    const root = makeNode("root", [
      makeNode("a", [
        makeNode("b", [
          leaf("processed", { type: "processed" }),
          leaf("processing", { type: "processing", tasksRemaining: 3 }),
        ]),
        makeNode("empty", []),
        leaf("failed", { type: "failed" }),
      ]),
      leaf("processing2", { type: "processing", tasksRemaining: 2 }),
    ]);

    const result = recomputeDescendantCounts(
      root,
      new Set(["root", "a", "b", "empty"]),
    );

    expect(child(child(result, 0), 0).data).toMatchObject({
      descendantsLeafCount: 2,
      descendantsNodeCount: 0,
      descendantsProcessingTaskCount: 3,
      descendantsProcessingLeafCount: 1,
      descendantsFailedCount: 0,
    });
    expect(child(result, 0).data).toMatchObject({
      descendantsLeafCount: 3,
      descendantsNodeCount: 2,
      descendantsProcessingTaskCount: 3,
      descendantsProcessingLeafCount: 1,
      descendantsFailedCount: 1,
    });
    expect(result.data).toMatchObject({
      descendantsLeafCount: 4,
      descendantsNodeCount: 3,
      descendantsProcessingTaskCount: 5,
      descendantsProcessingLeafCount: 2,
      descendantsFailedCount: 1,
    });
  });

  test("keeps the identity of every folder whose counts are already right", () => {
    const loaded = new Set(["root", "a", "b", "c"]);
    const counted = recomputeDescendantCounts(
      makeNode("root", [makeNode("a", [makeNode("b", [])]), makeNode("c", [])]),
      loaded,
    );
    expect(recomputeDescendantCounts(counted, loaded)).toBe(counted);

    const withFileInC = {
      ...counted,
      children: [
        counted.children[0],
        { ...child(counted, 1), children: [makeLeaf("doc.pdf", "uri-1")] },
      ],
    };
    const recounted = recomputeDescendantCounts(withFileInC, loaded);

    expect(recounted.children[0]).toBe(counted.children[0]);
    expect(recounted.data).toMatchObject({ descendantsLeafCount: 1 });
  });

  test("leaves the counts of a folder with an unloaded descendant as they are", () => {
    const root = makeNode("root", [
      makeNode("unloaded", []),
      makeNode("loaded", [makeLeaf("doc.pdf", "uri-1")]),
    ]);

    const result = recomputeDescendantCounts(root, new Set(["root", "loaded"]));

    expect(child(result, 1).data).toMatchObject({ descendantsLeafCount: 1 });
    expect(result.data).toBe(root.data);
  });
});
