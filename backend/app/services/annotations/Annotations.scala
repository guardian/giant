package services.annotations

import model.Uri
import model.annotations._
import model.frontend.{TreeEntry, TreeLeaf}
import model.ingestion.RemoteIngest
import services.annotations.Annotations.{AffectedResource, CopyDestination, DeleteItemResult, MoveItemResult}
import utils.attempt.{Attempt, Failure}
import org.neo4j.driver.Value


trait Annotations {
  def setup(): Either[Failure, Unit]

  //def (currentUser: String, workspaceId: String): Attempt[Boolean]
  def getAllWorkspacesMetadata(currentUser: String): Attempt[List[WorkspaceMetadata]]
  def getWorkspaceMetadata(currentUser: String, id: String): Attempt[WorkspaceMetadata]
  def getWorkspaceContents(currentUser: String, id: String, remoteIngestsToMixin: List[RemoteIngest] = List.empty): Attempt[TreeEntry[WorkspaceEntry]]
  def getBlobUrisInWorkspaceFolder(currentUser: String, workspaceId: String, folderId: String): Attempt[List[String]]

  // Lazy-loading read primitives (issue #744). These let the client fetch a workspace one level at
  // a time instead of dragging the whole tree on every open. Additive: nothing consumes them yet.

  // A single node plus its direct children only. Child folders come back as lazy TreeNodes with
  // empty children (the client fetches those on expand); child files carry their processing status
  // inline (a per-file lookup scoped to this folder, so it stays cheap). maybeNodeId = None returns
  // the workspace root node and its top-level children (the initial depth-1 load).
  //
  // At most maxChildren children are returned, folders first and then by name. The node's data
  // carries the folder's true childCount and childrenComplete, which is false when the list was cut.
  //
  // remoteIngestsToMixin are the workspace's in-progress Capture from URL jobs. Their placeholders
  // are added where they belong in this folder, as getWorkspaceContents does for the whole tree.
  def getWorkspaceChildren(currentUser: String, workspaceId: String, maybeNodeId: Option[String], maxChildren: Int, remoteIngestsToMixin: List[RemoteIngest] = List.empty): Attempt[TreeEntry[WorkspaceEntry]]

  // The path from the workspace root down to (but excluding) the given node, root first, with each
  // ancestor populated with its direct children — everything needed to materialise a deep-linked
  // node in the partial tree in a single round-trip. Empty when the node is the root.
  //
  // Each ancestor is bounded to maxChildren children like getWorkspaceChildren, except that the
  // child on the path to the node is always among them.
  // remoteIngestsToMixin is as for getWorkspaceChildren, applied to every ancestor.
  def getWorkspaceAncestors(currentUser: String, workspaceId: String, nodeId: String, maxChildren: Int, remoteIngestsToMixin: List[RemoteIngest] = List.empty): Attempt[List[TreeEntry[WorkspaceEntry]]]

  // Workspace-wide totals from one aggregate query (see WorkspaceAggregateStats): the summary header and
  // the polling "is anything processing?" decision, neither of which the client can derive from a
  // partially-loaded tree.
  def getWorkspaceAggregate(currentUser: String, workspaceId: String): Attempt[WorkspaceAggregateStats]

  def insertWorkspace(username: String, id: String, name: String, isPublic: Boolean, tagColor: String): Attempt[Unit]
  def updateWorkspaceName(currentUser: String, id: String, name: String): Attempt[Unit]
  def updateWorkspaceOwner(currentUser: String, id: String, owner: String): Attempt[Unit]
  def updateWorkspaceIsPublic(currentUser: String, id: String, isPublic: Boolean): Attempt[Unit]
  def updateWorkspaceFollowers(currentUser: String, id: String, followers: List[String]): Attempt[Unit]
  def deleteWorkspace(currentUser: String, workspace: String): Attempt[Unit]
  def addFolder(currentUser: String, workspaceId: String, parentFolderId: String, folderName: String): Attempt[String]
  def addOrGetFolder(currentUser: String, workspaceId: String, parentFolderId: String, folderName: String): Attempt[String]
  def addResourceToWorkspaceFolder(currentUser: String, fileName: String, uri: Uri, size: Option[Long], mimeType: Option[String], icon: String, workspaceId: String, folderId: String, nodeId: String): Attempt[String]
  def renameWorkspaceItem(currentUser: String, workspaceId: String, itemId: String, name: String): Attempt[Unit]
  def moveWorkspaceItem(currentUser: String, workspaceId: String, itemId: String, newWorkspaceId: Option[String], newParentId: Option[String]): Attempt[MoveItemResult]
  def deleteWorkspaceItem(currentUser: String, workspaceId: String, itemId: String): Attempt[DeleteItemResult]
  def getCopyDestination(user: String, workspaceId: String, newWorkspaceId: Option[String], newParentId: Option[String]): Attempt[CopyDestination]
  def postComment(currentUser: String, uri: Uri, text: String, anchor: Option[CommentAnchor]): Attempt[Unit]
  def getComments(uri: Uri): Attempt[List[Comment]]
  def deleteComment(currentUser: String, commentId: String): Attempt[Unit]
  def getBlobOwners(blobUri: String): Attempt[Set[String]]
}

object Annotations {
  // Resources nodes do not include folders or other workspace only artifacts (but do include blobs, emails etc)
  case class AffectedResource(workspaceNodeId: String, uri: Uri)

  object AffectedResource {
    def fromNeo4jValue(v: Value): Option[AffectedResource] = {
      if (v.get("uri").isNull || v.get("id").isNull) {
        None
      } else {
        Some(AffectedResource(v.get("id").asString(), Uri(v.get("uri").asString())))
      }
    }
  }

  case class DeleteItemResult(resourcesRemoved: List[AffectedResource])
  case class MoveItemResult(resourcesMoved: List[AffectedResource])

  case class CopyDestination(workspaceId: String, parentId: String)
}
