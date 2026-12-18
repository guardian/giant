import type { MockedFunction } from "vitest";
import { moveItems } from "./moveItem";
import { moveItem as moveItemApi } from "../../services/WorkspaceApi";
import { GiantState } from "../../types/redux/GiantState";
import { refreshWorkspaceFolders } from "./refreshWorkspaceFolders";

vi.mock("../../services/WorkspaceApi");
vi.mock("./refreshWorkspaceFolders");

const mockedMoveItemApi = moveItemApi as MockedFunction<typeof moveItemApi>;
const mockedRefresh = vi.mocked(refreshWorkspaceFolders);

// Only ids and nesting matter here: root holds a and folder1; folder1 holds b and folder2;
// folder2 holds c.
const entry = (id: string, children?: unknown[]) => ({ id, children });
const rootNode = entry("root", [
  entry("a"),
  entry("folder1", [entry("b"), entry("folder2", [entry("c")])]),
]);

function runThunk(thunk: ReturnType<typeof moveItems>) {
  const dispatch = vi.fn((action) => {
    if (typeof action === "function") {
      return action();
    }
  });
  const getState = () =>
    ({
      workspaces: { currentWorkspace: { id: "ws1", rootNode } },
    }) as GiantState;
  return thunk(dispatch, getState, null);
}

beforeEach(() => {
  vi.resetAllMocks();
  mockedMoveItemApi.mockResolvedValue(undefined as any);
});

describe("moveItems", () => {
  test("calls onEachSettled for every item", async () => {
    const onEachSettled = vi.fn();
    const thunk = moveItems(
      "ws1",
      ["a", "b", "c"],
      "ws1",
      "folder1",
      onEachSettled,
    );

    await runThunk(thunk);

    expect(mockedMoveItemApi).toHaveBeenCalledTimes(3);
    expect(onEachSettled).toHaveBeenCalledTimes(3);
  });

  test("calls onEachSettled even when an item matches newParentId", async () => {
    const onEachSettled = vi.fn();
    // "folder1" is both in itemIds and is the newParentId
    const thunk = moveItems(
      "ws1",
      ["a", "folder1", "b"],
      "ws1",
      "folder1",
      onEachSettled,
    );

    await runThunk(thunk);

    // "folder1" should be skipped for the API call
    expect(mockedMoveItemApi).toHaveBeenCalledTimes(2);
    // but onEachSettled should still fire for all 3 items
    expect(onEachSettled).toHaveBeenCalledTimes(3);
  });

  test("does not call moveItemApi for items matching newParentId", async () => {
    const thunk = moveItems("ws1", ["folder1"], "ws1", "folder1");

    await runThunk(thunk);

    expect(mockedMoveItemApi).not.toHaveBeenCalled();
  });

  // The first move triggers a refresh at once, and the throttle's trailing call covers the rest.
  test("refreshes the folders the items left and the folder they arrived in", async () => {
    await runThunk(moveItems("ws1", ["a", "c"], "ws1", "folder1"));

    expect(mockedRefresh).toHaveBeenCalledWith("ws1", [
      "root",
      "folder2",
      "folder1",
    ]);
  });

  test("refreshes only the folders the items left when they go to another workspace", async () => {
    await runThunk(moveItems("ws1", ["b"], "ws2"));

    expect(mockedRefresh).toHaveBeenCalledWith("ws1", ["folder1"]);
  });

  test("refreshes the actual parent of an item, wherever the selection was", async () => {
    await runThunk(moveItems("ws1", ["c"], "ws1", "root"));

    expect(mockedRefresh).toHaveBeenCalledWith("ws1", ["folder2", "root"]);
  });
});
