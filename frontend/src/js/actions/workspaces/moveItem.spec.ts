import type { MockedFunction } from "vitest";
import { moveItems } from "./moveItem";
import { moveItem as moveItemApi } from "../../services/WorkspaceApi";
import { AppActionType } from "../../types/redux/GiantActions";

vi.mock("../../services/WorkspaceApi");
vi.mock("./getWorkspace");

const mockedMoveItemApi = moveItemApi as MockedFunction<typeof moveItemApi>;

function runThunk(thunk: ReturnType<typeof moveItems>) {
  const dispatch = vi.fn((action) => {
    if (typeof action === "function") {
      return action();
    }
  });
  return thunk(dispatch, vi.fn() as any, null);
}

beforeEach(() => {
  mockedMoveItemApi.mockReset();
  mockedMoveItemApi.mockResolvedValue(undefined as any);
  vi.spyOn(console, "error").mockImplementation(() => {});
});

// The plain actions the thunk dispatched. The workspace reload is a mocked thunk, so it is left out.
async function actionsFrom(thunk: ReturnType<typeof moveItems>) {
  const dispatch = vi.fn();
  await thunk(dispatch, vi.fn() as any, null);
  return dispatch.mock.calls
    .map(([action]) => action)
    .filter((action) => action?.type);
}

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

  test("reports the items that failed to move, in one message", async () => {
    const error = new Error("Internal Server Error");
    mockedMoveItemApi.mockImplementation((_, itemId) =>
      itemId === "b"
        ? Promise.resolve(undefined as any)
        : Promise.reject(error),
    );
    const onEachSettled = vi.fn();

    const actions = await actionsFrom(
      moveItems(
        "ws1",
        ["a", "b", "c", "folder1"],
        "ws1",
        "folder1",
        onEachSettled,
      ),
    );

    // "folder1" is the destination, so it is not attempted and not counted
    expect(actions).toEqual([
      {
        type: AppActionType.APP_SHOW_ERROR,
        message: "Failed to move 2 of 3 items",
        error,
      },
    ]);
    expect(onEachSettled).toHaveBeenCalledTimes(4);
  });

  test("reports a single failed move without counts", async () => {
    mockedMoveItemApi.mockRejectedValue(new Error("Not Found"));

    const actions = await actionsFrom(
      moveItems("ws1", ["a"], "ws1", "folder1"),
    );

    expect(actions).toMatchObject([{ message: "Failed to move item" }]);
  });

  test("reports nothing when every move succeeds", async () => {
    const actions = await actionsFrom(
      moveItems("ws1", ["a", "b"], "ws1", "folder1"),
    );

    expect(actions).toEqual([]);
  });
});
