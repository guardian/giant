import { AppAction, AppActionType } from "../../types/redux/GiantActions";

// One message for a whole move or copy. The error bar shows a line for every error it is given, so
// reporting each item of a bulk move separately could fill the screen with the same sentence.
export function itemsFailedError(
  action: "move" | "copy",
  errors: unknown[],
  attempted: number,
): AppAction {
  // The reducer logs the error it is handed. Log the rest here so none is lost.
  errors.slice(1).forEach((error) => console.error(error));
  return {
    type: AppActionType.APP_SHOW_ERROR,
    message:
      attempted === 1
        ? `Failed to ${action} item`
        : `Failed to ${action} ${errors.length} of ${attempted} items`,
    error: errors[0],
  };
}
