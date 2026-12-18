import { copyItem as copyItemApi } from "../../services/WorkspaceApi";
import { AppActionType } from "../../types/redux/GiantActions";
import { GiantState } from "../../types/redux/GiantState";
import { copyItems } from "./copyItem";

vi.mock("../../services/WorkspaceApi");
vi.mock("./getWorkspace");

const mockedCopyItemApi = vi.mocked(copyItemApi);

// The plain actions the thunk dispatched. The workspace reload is a mocked thunk, so it is left out.
async function actionsFrom(thunk: ReturnType<typeof copyItems>) {
  const dispatch = vi.fn();
  await thunk(dispatch, vi.fn<() => GiantState>(), null);
  return dispatch.mock.calls
    .map(([action]) => action)
    .filter((action) => action?.type);
}

beforeEach(() => {
  mockedCopyItemApi.mockReset();
  mockedCopyItemApi.mockResolvedValue(new Response());
  vi.spyOn(console, "error").mockImplementation(() => {});
});

describe("copyItems", () => {
  test("copies every item to the other workspace", async () => {
    const actions = await actionsFrom(copyItems("ws1", ["a", "b"], "ws2"));

    expect(mockedCopyItemApi.mock.calls).toEqual([
      ["ws1", "a", "ws2", undefined],
      ["ws1", "b", "ws2", undefined],
    ]);
    expect(actions).toEqual([]);
  });

  test("reports the items that failed to copy, in one message", async () => {
    const error = new Error("Internal Server Error");
    mockedCopyItemApi.mockImplementation((_, itemId) =>
      itemId === "b" ? Promise.resolve(new Response()) : Promise.reject(error),
    );

    const actions = await actionsFrom(copyItems("ws1", ["a", "b", "c"], "ws2"));

    expect(actions).toEqual([
      {
        type: AppActionType.APP_SHOW_ERROR,
        message: "Failed to copy 2 of 3 items",
        error,
      },
    ]);
  });

  test("reports a single failed copy without counts", async () => {
    mockedCopyItemApi.mockRejectedValue(new Error("Not Found"));

    const actions = await actionsFrom(copyItems("ws1", ["a"], "ws2"));

    expect(actions).toMatchObject([{ message: "Failed to copy item" }]);
  });
});
