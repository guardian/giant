import ReactDOM from "react-dom";
import { act, Simulate } from "react-dom/test-utils";
import { VideoVerifier } from "./VideoVerifier";
import authFetch from "../util/auth/authFetch";

vi.mock("../util/auth/authFetch", () => ({ default: vi.fn() }));

const items = ["one", "two"].map((assignmentId) => ({
  assignmentId,
  bucket: "investigations-data-dev",
  key: "video.mp4",
}));

function assignmentResponse(assignments = items) {
  return new Response(
    JSON.stringify({
      assignments,
      categories: ["Dance", "Kitchen", "Mum - daughter/son"],
    }),
  );
}

describe("VideoVerifier", () => {
  let container: HTMLDivElement;
  const save = vi.fn<() => Promise<Response>>();
  const scrollIntoView = Object.getOwnPropertyDescriptor(
    Element.prototype,
    "scrollIntoView",
  );

  beforeAll(() => {
    Object.defineProperty(Element.prototype, "scrollIntoView", {
      configurable: true,
      value: vi.fn(),
    });
  });

  afterAll(() => {
    if (scrollIntoView) {
      Object.defineProperty(
        Element.prototype,
        "scrollIntoView",
        scrollIntoView,
      );
    } else {
      Reflect.deleteProperty(Element.prototype, "scrollIntoView");
    }
  });

  beforeEach(() => {
    vi.resetAllMocks();
    container = document.createElement("div");
    document.body.appendChild(container);
    save.mockResolvedValue(new Response(null, { status: 204 }));
    vi.mocked(authFetch).mockImplementation(async (url) => {
      if (url === "/api/video-verifier/assignments") {
        return assignmentResponse();
      }
      if (url === "/api/video-verifier/fetch") {
        return new Response(
          JSON.stringify({
            "investigations-data-dev/video.mp4":
              "https://example.com/video.mp4",
          }),
        );
      }
      if (url === "/api/video-verifier/responses") return save();
      throw new Error(`Unexpected request: ${url}`);
    });
  });

  afterEach(() => {
    act(() => {
      ReactDOM.unmountComponentAtNode(container);
    });
    container.remove();
    vi.restoreAllMocks();
  });

  async function render() {
    await act(async () => {
      ReactDOM.render(<VideoVerifier />, container);
    });
  }

  async function click(text: string) {
    const button = Array.from(container.querySelectorAll("button")).find(
      (button) => button.textContent?.includes(text),
    );
    expect(button).toBeDefined();
    await act(async () => {
      Simulate.click(button!);
    });
  }

  function addNotes(value: string) {
    const input = container.querySelector<HTMLInputElement>(
      'input[placeholder="add any notes here... (optional)"]',
    )!;
    act(() => {
      input.value = value;
      Simulate.change(input);
    });
    return input;
  }

  function postedResponses() {
    return vi
      .mocked(authFetch)
      .mock.calls.filter(([url]) => url === "/api/video-verifier/responses")
      .map(([, options]) => JSON.parse(String(options?.body)));
  }

  function selectCategory(category: string, checked = true) {
    const label = Array.from(container.querySelectorAll("label")).find(
      (label) => label.textContent === category,
    )!;
    const input = container.querySelector<HTMLInputElement>(
      `#${label.htmlFor}`,
    )!;
    act(() => {
      input.checked = checked;
      Simulate.change(input);
    });
    return input;
  }

  it("loads assignments and signed videos without a Google form or pasted spreadsheet", async () => {
    await render();
    expect(authFetch).toHaveBeenCalledWith("/api/video-verifier/assignments");
    expect(container.querySelector("video")?.src).toBe(
      "https://example.com/video.mp4",
    );
    expect(container.querySelector("iframe, form")).toBeNull();
    expect(container.textContent).toContain("0 of 2");
  });

  it.each([true, false])(
    "has no table or copy markers when the list is empty: %s",
    async (empty) => {
      if (empty)
        vi.mocked(authFetch).mockResolvedValueOnce(assignmentResponse([]));
      await render();
      expect(
        container.querySelector("table, [data-tabular-copy-marker]"),
      ).toBeNull();
    },
  );

  it("separates the key list, video and response controls into three columns", async () => {
    await render();
    const columns = container.querySelectorAll("section");
    expect(
      Array.from(columns, (column) => column.getAttribute("aria-label")),
    ).toEqual(["Assigned videos", "Video player", "Verification response"]);
    expect(columns[0].querySelectorAll("li button")).toHaveLength(2);
    expect(columns[1].querySelector("video")).not.toBeNull();
    expect(columns[1].querySelector('input[type="range"]')).not.toBeNull();
    expect(columns[2].querySelectorAll('input[type="checkbox"]')).toHaveLength(
      3,
    );
    expect(
      columns[2].querySelector(
        'input[placeholder="add any notes here... (optional)"]',
      ),
    ).not.toBeNull();
    expect(columns[2].querySelector('[role="switch"]')).not.toBeNull();
    expect(columns[2].textContent).toContain("Save and next");
    expect(container.firstElementChild).toHaveProperty("style.display", "grid");
    expect(container.firstElementChild).toHaveProperty(
      "style.gridTemplateColumns",
      "minmax(0, 1.5fr) minmax(0, 2fr) minmax(0, 1.5fr)",
    );
  });

  it("jumps to the clicked key and submits a response for that assignment", async () => {
    vi.mocked(authFetch)
      .mockResolvedValueOnce(
        assignmentResponse([items[0], { ...items[1], key: "second.mp4" }]),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            "investigations-data-dev/video.mp4":
              "https://example.com/video.mp4",
            "investigations-data-dev/second.mp4":
              "https://example.com/second.mp4",
          }),
        ),
      );
    await render();
    await click("second.mp4");
    const selected = container.querySelector('[aria-current="true"]');
    expect(selected?.textContent).toBe("second.mp4");
    expect(selected).toHaveProperty("style.fontWeight", "bold");
    expect(container.querySelector("li button")).toHaveProperty(
      "style.fontWeight",
      "normal",
    );
    expect(
      vi.mocked(Element.prototype.scrollIntoView).mock.contexts.at(-1),
    ).toBe(selected);
    expect(container.querySelector("video")?.src).toBe(
      "https://example.com/second.mp4",
    );
    expect(save).not.toHaveBeenCalled();
    await click("Save and next");
    expect(postedResponses()[0].assignmentId).toBe("two");
    expect(container.querySelector("video")?.src).toBe(
      "https://example.com/video.mp4",
    );
    const completed =
      container.querySelectorAll<HTMLButtonElement>("li button")[1];
    expect(completed.disabled).toBe(true);
    expect(completed.style.color).toBe("gray");
    expect(completed.style.fontWeight).toBe("normal");
    expect(container.querySelector('[aria-current="true"]')).toHaveProperty(
      "style.fontWeight",
      "bold",
    );
  });

  it("waits for acknowledgement and tracks distinct assignments of the same video", async () => {
    const pending = Promise.withResolvers<Response>();
    save.mockReturnValueOnce(pending.promise);
    await render();
    addNotes("literal & notes");
    selectCategory("Dance");
    selectCategory("Mum - daughter/son");
    act(() => {
      Simulate.click(container.querySelector('[role="switch"]')!);
    });
    await click("Save and next");
    expect(container.textContent).toContain("submitting...");
    expect(container.textContent).toContain("0 of 2");
    expect(
      Array.from(
        container.querySelectorAll<HTMLButtonElement>("li button"),
      ).every((button) => button.disabled),
    ).toBe(true);
    act(() => {
      Simulate.keyUp(container.firstElementChild!, { key: "ArrowDown" });
      Simulate.click(container.querySelectorAll("li button")[1]);
    });
    expect(save).toHaveBeenCalledTimes(1);

    await act(async () => {
      pending.resolve(new Response(null, { status: 204 }));
    });
    expect(container.textContent).toContain("1 of 2");
    expect(postedResponses()[0]).toEqual({
      assignmentId: "one",
      categories: ["Dance", "Mum - daughter/son"],
      isGoodToIncludeInVisual: true,
      notes: "literal & notes",
    });
    await click("Save and next");
    expect(postedResponses()[1]).toEqual({
      assignmentId: "two",
      categories: [],
      isGoodToIncludeInVisual: false,
      notes: "",
    });
    expect(container.textContent).toContain("All assigned videos reviewed");
  });

  it("preserves answers on failed saves and retries the same response", async () => {
    save.mockRejectedValueOnce(new Error("Service Unavailable"));
    await render();
    const notes = addNotes("Keep these answers");
    selectCategory("Kitchen");
    await click("Save and next");
    expect(container.querySelector('[role="alert"]')?.textContent).toContain(
      "could not be confirmed as saved",
    );
    expect(notes.value).toBe("Keep these answers");
    expect(container.textContent).toContain("0 of 2");
    await click("Save and next");
    expect(postedResponses()[0]).toEqual(postedResponses()[1]);
    expect(container.textContent).toContain("1 of 2");
  });

  it("lets users select and deselect the categories supplied by the API", async () => {
    await render();
    selectCategory("Dance");
    selectCategory("Kitchen");
    selectCategory("Dance", false);
    await click("Save and next");
    expect(postedResponses()[0].categories).toEqual(["Kitchen"]);
  });

  it("shows loading errors and lets the user retry", async () => {
    vi.mocked(authFetch).mockRejectedValueOnce(
      new Error("Service Unavailable"),
    );
    await render();
    expect(container.querySelector('[role="alert"]')?.textContent).toContain(
      "Unable to load your assignments",
    );
    expect(container.textContent).not.toContain("No pending assignments");
    await click("Reload assignments");
    expect(container.querySelector("video")).not.toBeNull();
    expect(container.querySelector('[role="alert"]')).toBeNull();
  });

  it("does not request signed URLs when there are no assignments", async () => {
    vi.mocked(authFetch).mockResolvedValueOnce(assignmentResponse([]));
    await render();
    expect(authFetch).toHaveBeenCalledTimes(1);
    expect(container.textContent).toContain("No pending assignments");
  });

  it("does not confuse assignment IDs with inherited object properties", async () => {
    vi.mocked(authFetch).mockResolvedValueOnce(
      assignmentResponse([{ ...items[0], assignmentId: "constructor" }]),
    );
    await render();
    await click("Save and next");
    expect(postedResponses()[0].assignmentId).toBe("constructor");
    expect(container.textContent).toContain("All assigned videos reviewed");
  });

  it("does not submit when arrow keys are used in a category input", async () => {
    await render();
    const input = container.querySelector<HTMLInputElement>(
      'input[type="checkbox"]',
    )!;
    expect(input).not.toBeNull();
    act(() => {
      Simulate.keyUp(input, { key: "ArrowDown" });
    });
    expect(save).not.toHaveBeenCalled();
  });
});
