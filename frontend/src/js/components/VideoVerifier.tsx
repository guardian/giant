import {
  KeyboardEventHandler,
  useCallback,
  useEffect,
  useRef,
  useState,
} from "react";
import {
  EuiButton,
  EuiCheckbox,
  EuiText,
  EuiLoadingSpinner,
  EuiProgress,
  EuiFieldText,
  EuiSwitch,
  EuiCallOut,
  EuiLink,
} from "@elastic/eui";
import authFetch from "../util/auth/authFetch";

interface InputItem {
  assignmentId: string;
  bucket: string;
  key: string;
}

interface AssignmentsResponse {
  assignments: InputItem[];
  categories: string[];
}

export const VideoVerifier = () => {
  const [playbackRate, setPlaybackRate] = useState(4.0);
  const [input, setInput] = useState<InputItem[]>([]);
  const [preSignedUrls, setPreSignedUrls] = useState<Record<string, string>>(
    {},
  );

  const [currentInputItem, setCurrentInputItem] = useState<InputItem | null>(
    null,
  );
  const maybeCurrentPreSignedUrl =
    currentInputItem &&
    preSignedUrls[`${currentInputItem.bucket}/${currentInputItem.key}`];

  const [categoryOptions, setCategoryOptions] = useState<string[]>([]);
  const [categories, setCategories] = useState<string[]>([]);
  const [isGoodToIncludeInVisual, setIsGoodToIncludeInVisual] = useState(false);
  const [notes, setNotes] = useState<string>("");

  const [results, setResults] = useState<Set<string>>(() => new Set());
  const countOfCompleted = results.size;

  const [isSubmitting, setIsSubmitting] = useState(false);
  const [isLoading, setIsLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [reloadCount, setReloadCount] = useState(0);
  const submittingRef = useRef(false);
  const assignmentListRef = useRef<HTMLDivElement>(null);

  const storeVerificationResult = useCallback(async () => {
    if (submittingRef.current || isLoading) return;
    if (!currentInputItem || !maybeCurrentPreSignedUrl) {
      setLoadError("Select a video before submitting a response.");
      return;
    }
    submittingRef.current = true;
    setIsSubmitting(true);
    setLoadError(null);
    const { assignmentId } = currentInputItem;
    try {
      await authFetch("/api/video-verifier/responses", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          assignmentId,
          categories,
          isGoodToIncludeInVisual,
          notes,
        }),
      });
      setResults((prev) => new Set(prev).add(assignmentId));
    } catch (error: unknown) {
      setLoadError(
        `Your response could not be confirmed as saved: ${error instanceof Error ? error.message : String(error)}. Your answers are still here; please retry, or reload assignments if this persists.`,
      );
    } finally {
      submittingRef.current = false;
      setIsSubmitting(false);
    }
  }, [
    currentInputItem,
    categories,
    isGoodToIncludeInVisual,
    notes,
    isLoading,
    maybeCurrentPreSignedUrl,
  ]);

  useEffect(() => {
    if (currentInputItem) {
      setCategories([]);
      setIsGoodToIncludeInVisual(false);
      setNotes("");
    }
  }, [currentInputItem]);

  const reload = () => {
    if (submittingRef.current) return;
    if (
      input.length === 0 ||
      window.confirm(
        "Reload your assignments? Unsaved changes will be lost; saved responses will be kept.",
      )
    ) {
      setReloadCount((count) => count + 1);
    }
  };

  const selectInputItem = (item: InputItem) => {
    if (submittingRef.current || isLoading || results.has(item.assignmentId))
      return;
    setLoadError(null);
    setCurrentInputItem(item);
  };

  const keyHandler: KeyboardEventHandler<HTMLDivElement> = ({
    key,
    target,
  }) => {
    if (
      isSubmitting ||
      isLoading ||
      !currentInputItem ||
      target instanceof HTMLInputElement ||
      target instanceof HTMLTextAreaElement ||
      target instanceof HTMLSelectElement
    ) {
      return;
    }
    switch (key) {
      case "ArrowUp": {
        const maybePreviousInputItem = input.find(
          (item, index, arr) =>
            arr[index + 1] === currentInputItem &&
            !results.has(item.assignmentId),
        );
        return (
          maybePreviousInputItem && selectInputItem(maybePreviousInputItem)
        );
      }
      case "ArrowDown":
        return storeVerificationResult();
    }
  };

  useEffect(() => {
    assignmentListRef.current
      ?.querySelector('[aria-current="true"]')
      ?.scrollIntoView({ behavior: "smooth", block: "nearest" });
  }, [currentInputItem]);

  useEffect(() => {
    const maybeNextInputItem = input.find(
      ({ assignmentId }) => !results.has(assignmentId),
    );
    if (maybeNextInputItem) {
      setCurrentInputItem(maybeNextInputItem);
    } else {
      setCurrentInputItem(null);
    }
  }, [results, input]);

  useEffect(() => {
    let cancelled = false;
    setInput([]);
    setCategoryOptions([]);
    setResults(new Set());
    setCurrentInputItem(null);
    setPreSignedUrls({});
    setLoadError(null);
    setIsLoading(true);
    const load = async () => {
      try {
        const response = await authFetch("/api/video-verifier/assignments");
        const data: AssignmentsResponse = await response.json();
        const items = data.assignments;
        if (cancelled) return;
        const urls: Record<string, string> =
          items.length === 0
            ? {}
            : await authFetch("/api/video-verifier/fetch", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(items),
              }).then((response) => response.json());
        if (!cancelled) {
          setCategoryOptions(data.categories);
          setPreSignedUrls(urls);
          setInput(items);
        }
      } catch (error: unknown) {
        if (!cancelled) {
          setLoadError(
            `Unable to load your assignments: ${error instanceof Error ? error.message : String(error)}. Please retry.`,
          );
        }
      } finally {
        if (!cancelled) setIsLoading(false);
      }
    };
    void load();
    return () => {
      cancelled = true;
    };
  }, [reloadCount]);

  const videoPlayerRef = useRef<HTMLVideoElement>(null);

  return (
    <div
      style={{
        display: "grid",
        gridTemplateColumns: "minmax(0, 1.5fr) minmax(0, 2fr) minmax(0, 1.5fr)",
        alignItems: "start",
        gap: "16px",
        padding: "16px",
        width: "100%",
        boxSizing: "border-box",
      }}
      tabIndex={0} // to make key handler work
      onKeyUp={keyHandler}
    >
      <section aria-label="Assigned videos" style={{ minWidth: 0 }}>
        <p>
          Videos assigned to you. Responses are saved before moving to the next
          video.
        </p>
        {loadError && (
          <EuiCallOut title={loadError} color="danger" role="alert" />
        )}
        <div
          ref={assignmentListRef}
          style={{
            overflowY: "auto",
            maxHeight: "calc(100vh - 200px)",
            marginBottom: "10px",
          }}
        >
          {input.length > 0 ? (
            <ul style={{ listStyle: "none", margin: 0, padding: 0 }}>
              {input.map((item) => (
                <li key={item.assignmentId} style={{ marginBottom: "8px" }}>
                  <EuiLink
                    disabled={
                      isSubmitting ||
                      isLoading ||
                      results.has(item.assignmentId)
                    }
                    aria-current={
                      currentInputItem?.assignmentId === item.assignmentId
                        ? "true"
                        : undefined
                    }
                    style={{
                      display: "block",
                      width: "100%",
                      textAlign: "left",
                      overflowWrap: "anywhere",
                      fontWeight:
                        currentInputItem?.assignmentId === item.assignmentId
                          ? "bold"
                          : "normal",
                      color: results.has(item.assignmentId)
                        ? "gray"
                        : undefined,
                    }}
                    onClick={() => selectInputItem(item)}
                  >
                    {item.key}
                  </EuiLink>
                </li>
              ))}
            </ul>
          ) : (
            <p>
              {isLoading
                ? "Loading assignments..."
                : loadError
                  ? "Assignments could not be loaded"
                  : "No videos are currently assigned to you"}
            </p>
          )}
        </div>
        {input.length > 0 && (
          <EuiProgress
            label="Progress"
            value={countOfCompleted}
            max={input.length}
            size="l"
            valueText={`${countOfCompleted} of ${input.length}`}
          />
        )}
        <div style={{ marginTop: "10px" }}>
          <EuiButton disabled={isSubmitting || isLoading} onClick={reload}>
            Reload assignments
          </EuiButton>
        </div>
      </section>
      <section
        aria-label="Video player"
        style={{ minWidth: 0, textAlign: "center" }}
      >
        {isLoading && (
          <div>
            <EuiLoadingSpinner /> Loading assignments and video URLs...
          </div>
        )}
        {currentInputItem && maybeCurrentPreSignedUrl ? (
          <>
            <label>
              Playback Rate:
              <input
                type="range"
                min="0.25"
                max="10.0"
                step="0.25"
                value={playbackRate}
                onChange={(e) => {
                  const rate = parseFloat(e.target.value);
                  setPlaybackRate(rate);
                  const videoElement = videoPlayerRef.current;
                  if (videoElement) {
                    videoElement.playbackRate = rate;
                  }
                }}
              />
              {playbackRate.toFixed(2)}x
            </label>
            <div>
              <video
                key={currentInputItem.assignmentId}
                ref={videoPlayerRef}
                autoPlay
                controls
                muted
                loop
                style={{
                  width: "100%",
                  height: "calc(100vh - 180px)",
                  objectFit: "contain",
                }}
                onPlay={(e) => {
                  e.currentTarget.playbackRate = playbackRate;
                }}
                src={maybeCurrentPreSignedUrl}
              />
            </div>
          </>
        ) : (
          <h1>
            {!isLoading && !loadError && (
              <em>
                {input.length > 0
                  ? "All assigned videos reviewed"
                  : "No pending assignments"}
              </em>
            )}
          </h1>
        )}
      </section>
      <section aria-label="Verification response" style={{ minWidth: 0 }}>
        {currentInputItem &&
          maybeCurrentPreSignedUrl &&
          (isSubmitting ? (
            <div>
              <EuiLoadingSpinner /> submitting...
            </div>
          ) : (
            <>
              <div style={{ marginBottom: "10px", textAlign: "left" }}>
                <EuiText>Categories (select all that apply)</EuiText>
                {categoryOptions.map((category, index) => (
                  <EuiCheckbox
                    key={category}
                    id={`video-verifier-category-${index}`}
                    label={category}
                    checked={categories.includes(category)}
                    onChange={(e) => {
                      const checked = e.target.checked;
                      setCategories((previous) =>
                        checked
                          ? [...previous, category]
                          : previous.filter((value) => value !== category),
                      );
                    }}
                  />
                ))}
              </div>
              <div style={{ marginBottom: "10px" }}>
                <EuiFieldText
                  fullWidth
                  value={notes}
                  placeholder="add any notes here... (optional)"
                  onChange={(e) => setNotes(e.target.value)}
                  onKeyUp={(e) => {
                    e.stopPropagation(); // ensures the keyboard shortcuts don't trigger while typing notes
                  }}
                />
              </div>
              <div style={{ marginBottom: "10px" }}>
                <EuiSwitch
                  label="Good to include in visual?"
                  checked={isGoodToIncludeInVisual}
                  onChange={(e) => setIsGoodToIncludeInVisual(e.target.checked)}
                />
              </div>
              <EuiButton onClick={() => storeVerificationResult()}>
                Save and next (down arrow)
              </EuiButton>
            </>
          ))}
      </section>
    </div>
  );
};
