import React, { useEffect, useState } from "react";
import {
  deleteWithChildren,
  fetchAffectedCollections,
} from "../../services/ResourceApi";
import { GiantState } from "../../types/redux/GiantState";
import { connect } from "react-redux";
import Modal from "../UtilComponents/Modal";
import { ProgressAnimation } from "../UtilComponents/ProgressAnimation";
import { isTreeLeaf, TreeEntry } from "../../types/Tree";
import { WorkspaceEntry } from "../../types/Workspaces";

export type ModalStatus = "unconfirmed" | "doing" | "done" | "failed";

export function DeleteModal({
  deleteItemHandler,
  isOpen,
  setModalOpen,
  deleteStatus,
  entry,
  confirmation,
  proceedDisabled,
}: {
  deleteItemHandler: () => void;
  isOpen: boolean;
  setModalOpen: (value: boolean) => void;
  deleteStatus: ModalStatus;
  entry: Pick<TreeEntry<WorkspaceEntry>, "id" | "name"> | null;
  confirmation?: React.ReactNode;
  proceedDisabled?: boolean;
}) {
  if (entry !== null) {
    const isRemoteIngest = entry.id.startsWith("RemoteIngest");
    const modalTitle: Record<ModalStatus, string> = {
      unconfirmed: `${isRemoteIngest ? "Dismiss" : "Delete"} item from Giant?`,
      doing: `${isRemoteIngest ? "Dismissing" : "Deleting"} item from Giant`,
      done: `Item ${isRemoteIngest ? "dismissed" : "deleted"} from Giant`,
      failed: `Failed to ${isRemoteIngest ? "dismiss" : "delete"} item from Giant`,
    };

    const modalMessage: Record<ModalStatus, React.ReactNode> = {
      unconfirmed:
        confirmation ??
        `This will ${
          isRemoteIngest ? "dismiss the failed capture" : "delete the file"
        } [${entry.name}] from Giant. It cannot be undone. Are you sure you want to proceed?`,
      doing: "",
      done: `This item has been successfully ${isRemoteIngest ? "dismissed" : "deleted"} from Giant.`,
      failed: `Failed to ${isRemoteIngest ? "dismiss" : "delete"} item from Giant. Please contact the administrator to ${isRemoteIngest ? "dismiss" : "delete"} this item.`,
    };

    return (
      <ConfirmModal
        handler={deleteItemHandler}
        isOpen={isOpen}
        setModalOpen={setModalOpen}
        status={deleteStatus}
        modalTitle={modalTitle}
        modalMessage={modalMessage}
        proceedDisabled={proceedDisabled}
      />
    );
  }

  return null;
}

export type DeleteWithChildrenTarget = {
  uri: string;
  name: string;
  showAffectedCollections: boolean;
};

export function DeleteWithChildrenModal({
  target,
  onDismiss,
}: {
  target: DeleteWithChildrenTarget;
  onDismiss: () => void;
}) {
  const { uri, name, showAffectedCollections } = target;
  const [status, setStatus] = useState<ModalStatus>("unconfirmed");
  const [collections, setCollections] = useState<string[] | null>(
    showAffectedCollections ? null : [],
  );
  const [previewFailed, setPreviewFailed] = useState(false);

  useEffect(() => {
    if (!showAffectedCollections) return;

    let active = true;
    fetchAffectedCollections(uri).then(
      (result) => {
        if (active) setCollections(result);
      },
      () => {
        if (active) setPreviewFailed(true);
      },
    );
    return () => {
      active = false;
    };
  }, [uri, showAffectedCollections]);

  async function confirm() {
    setStatus("doing");
    try {
      await deleteWithChildren(uri);
      window.location.reload();
    } catch {
      setStatus("failed");
    }
  }

  return (
    <DeleteModal
      entry={{ id: uri, name }}
      isOpen
      deleteStatus={status}
      setModalOpen={(open) => {
        if (!open && status !== "doing") onDismiss();
      }}
      deleteItemHandler={confirm}
      proceedDisabled={collections === null}
      confirmation={
        previewFailed ? (
          "Could not load the affected collections."
        ) : collections === null ? (
          <ProgressAnimation />
        ) : (
          <>
            {!!collections.length && (
              <>
                <p>Files in "{name}" exist in the following collections:</p>
                <ul
                  style={{ paddingInlineStart: "1.5em", marginBlockEnd: "1em" }}
                >
                  {collections.map((collection) => (
                    <li key={collection}>{collection}</li>
                  ))}
                </ul>
              </>
            )}
            <p>
              This will permanently delete "{name}"
              {showAffectedCollections ? " and its contents" : ""} from Giant,
              in all the locations listed above. Do you want to continue?
            </p>
          </>
        )
      }
    />
  );
}

export function RemoveFromWorkspaceModal({
  removeHandler,
  isOpen,
  setModalOpen,
  removeStatus,
  entry,
}: {
  removeHandler: () => void;
  isOpen: boolean;
  setModalOpen: (value: boolean) => void;
  removeStatus: ModalStatus;
  entry: null | TreeEntry<WorkspaceEntry>;
}) {
  if (entry !== null) {
    const removeMessage = isTreeLeaf(entry)
      ? `This will remove the file [${entry.name}] from the current workspace. It cannot be undone. Are you sure you want to proceed?`
      : `This will remove the selection [${entry.name}] and everything nested inside it from your workspace. It cannot be undone. Are you sure you want to proceed?`;

    const modalTitle: Record<ModalStatus, string> = {
      unconfirmed: "Remove item from workspace?",
      doing: "Removing item from workspace",
      done: "Item removed from workspace",
      failed: "Failed to remove item from workspace",
    };

    const modalMessage: Record<ModalStatus, string> = {
      unconfirmed: removeMessage,
      doing: "",
      done: "This item has been successfully removed from workspace.",
      failed:
        "Failed to remove item. Please contact the administrator to delete this item.",
    };

    return (
      <ConfirmModal
        handler={removeHandler}
        isOpen={isOpen}
        setModalOpen={setModalOpen}
        status={removeStatus}
        modalTitle={modalTitle}
        modalMessage={modalMessage}
      />
    );
  }

  return null;
}

function ConfirmModal({
  handler,
  isOpen,
  setModalOpen,
  status,
  modalTitle,
  modalMessage,
  proceedDisabled,
}: {
  handler: () => void;
  isOpen: boolean;
  setModalOpen: (value: boolean) => void;
  status: ModalStatus;
  modalTitle: Record<ModalStatus, string>;
  modalMessage: Record<ModalStatus, React.ReactNode>;
  proceedDisabled?: boolean;
}) {
  const onDismiss = () => {
    setModalOpen(false);
  };

  const handle = () => {
    try {
      handler();
    } catch (e) {
      console.error("Error handling item", e);
    }
  };

  const spinner = status === "doing" ? <ProgressAnimation /> : false;

  return (
    <React.Fragment>
      <Modal isOpen={isOpen} isDismissable={true} dismiss={onDismiss}>
        <div className="form form-full-width">
          <h2 className="modal__title">{modalTitle[status]}</h2>
          <div className="form__row">{modalMessage[status]}</div>
          <div className="form__row btn-group btn-group--left">
            {status === "unconfirmed" && (
              <>
                <button className="btn" onClick={onDismiss}>
                  Cancel
                </button>
                <button
                  className="btn"
                  onClick={handle}
                  disabled={proceedDisabled}
                >
                  Proceed
                </button>
              </>
            )}
            {status === "done" && (
              <>
                <button
                  className="btn"
                  onClick={() => (document.location.href = "/")}
                >
                  Giant Home
                </button>
                <button className="btn" onClick={onDismiss}>
                  Close
                </button>
              </>
            )}
            {status === "failed" && (
              <button className="btn" onClick={onDismiss}>
                Cancel
              </button>
            )}
            {spinner}
          </div>
        </div>
      </Modal>
    </React.Fragment>
  );
}

function mapStateToProps(state: GiantState) {
  return {
    resource: state.resource,
  };
}

export default connect(mapStateToProps)(DeleteModal);
