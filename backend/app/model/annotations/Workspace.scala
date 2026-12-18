package model.annotations

import model._
import model.frontend._
import model.frontend.user.PartialUser
import model.user.DBUser
import org.neo4j.driver.Value
import play.api.libs.json.Json.JsValueWrapper
import play.api.libs.json.{Format, JsNumber, JsObject, JsResult, JsString, JsSuccess, JsValue, Json, Reads, Writes}

sealed abstract class ProcessingStage
object ProcessingStage {
  case class Processing(tasksRemaining: Int, note: Option[String]) extends ProcessingStage
  case object Processed extends ProcessingStage
  case object Failed extends ProcessingStage

  implicit val format: Format[ProcessingStage] = Format(
    (value: JsValue) => (value \ "type").validate[String].flatMap {
      case "processing" =>
        for {
          tasksRemaining <- (value \ "tasksRemaining").validate[Int]
          note <- (value \ "note").validateOpt[String]
        } yield {
          Processing(tasksRemaining, note)
        }

      case "processed" =>
        JsSuccess(Processed)

      case "failed" =>
        JsSuccess(Failed)
    }
    ,
    {
      case Processing(tasksRemaining, note) =>
        val mandatory = Map("type" -> JsString("processing"), "tasksRemaining" -> JsNumber(tasksRemaining))
        val optional = note.map(n => "note" -> JsString(n))

        JsObject(mandatory ++ optional)

      case Processed =>
        Json.obj("type" -> "processed")

      case Failed =>
        Json.obj("type" -> "failed")
    }
  )
}

sealed trait WorkspaceEntry {
  def addedBy: PartialUser
  def addedOn: Option[Long]
  def maybeParentId: Option[String]
  def maybeCapturedFromURL: Option[String]
}

case class WorkspaceNode(
  addedBy: PartialUser,
  addedOn: Option[Long],
  maybeParentId: Option[String],
  maybeCapturedFromURL: Option[String] = None,


  descendantsLeafCount: Long,
  descendantsNodeCount: Long,
  descendantsProcessingTaskCount: Long,
  descendantsProcessingLeafCount: Long,
  descendantsFailedCount: Long,

  // Set only on a folder returned by the bounded lazy-loading reads (#744 Stage 3.6), where the
  // children list may have been cut at the configured limit. childCount is the folder's true number
  // of direct children; childrenComplete says whether the list holds all of them. Both are omitted
  // from the eager whole-tree response, which is always complete.
  childCount: Option[Long] = None,
  childrenComplete: Option[Boolean] = None
) extends WorkspaceEntry

case class WorkspaceLeaf(
  addedBy: PartialUser,
  addedOn: Option[Long],
  maybeParentId: Option[String],
  maybeCapturedFromURL: Option[String] = None,

  processingStage: ProcessingStage,
  uri: String,
  mimeType: String,
  // there are nodes in Playground where this is null, which breaks things
  // if I don't make it optional
  size: Option[Long],
) extends WorkspaceEntry


object WorkspaceEntry {
  implicit val format: Format[WorkspaceEntry] = new Format[WorkspaceEntry] {
    override def writes(entry: WorkspaceEntry): JsValue = entry match {
      case e: WorkspaceNode => nodeFormat.writes(e)
      case e: WorkspaceLeaf => leafFormat.writes(e)
    }

    override def reads(json: JsValue): JsResult[WorkspaceEntry] = (json \ "uri").toOption match {
      case Some(_) => leafFormat.reads(json)
      case _ => nodeFormat.reads(json)
    }
  }

  private val nodeFormat: Format[WorkspaceNode] = Json.format[WorkspaceNode]
  private val leafFormat: Format[WorkspaceLeaf] = Json.format[WorkspaceLeaf]

  def fromNeo4jValue(
    v: Value,
    createdBy: PartialUser,
    maybeParentId: Option[String],
    maybeCapturedFromURL: Option[String],
    numberOfTodos: Int,
    note: Option[String],
    hasFailures: Boolean
  ): TreeEntry[WorkspaceEntry] = {
    val processingStage = if (hasFailures) {
      ProcessingStage.Failed
    } else if (numberOfTodos > 0) {
      ProcessingStage.Processing(numberOfTodos, note)
    } else {
      ProcessingStage.Processed
    }

    v.get("type").asString() match {
      case "folder" => TreeNode[WorkspaceNode](
        id = v.get("id").asString(),
        name = v.get("name").asString(),
        data = WorkspaceNode(
          addedBy = createdBy,
          addedOn = v.get("addedOn").optionally(_.asLong()),
          maybeParentId = maybeParentId,
          maybeCapturedFromURL = maybeCapturedFromURL,
          descendantsLeafCount = 0,
          descendantsNodeCount = 0,
          descendantsProcessingTaskCount = 0,
          descendantsProcessingLeafCount = 0,
          descendantsFailedCount = 0,
        ),
        children = List.empty
      )
      case "file" => TreeLeaf[WorkspaceLeaf](
        id = v.get("id").asString(),
        name = v.get("name").asString(),
        // we load the entire tree up front for workspaces, so no leaves are expandable
        // (they'd only be expandable if they had children which we were not yet returning to the client)
        isExpandable = false,
        data = WorkspaceLeaf(
          addedBy = createdBy,
          addedOn = v.get("addedOn").optionally(_.asLong()),
          maybeParentId = maybeParentId,
          maybeCapturedFromURL = maybeCapturedFromURL,
          processingStage = processingStage,
          uri = v.get("uri").asString(),
          mimeType = v.get("mimeType").asString(),
          // there are nodes in Playground where this is null, which breaks things
          // if I don't make it optional
          size = v.get("size").optionally(_.asLong()),
        )
      )
    }
  }
}

case class WorkspaceMetadata(id: String,
                             name: String,
                             isPublic: Boolean,
                             tagColor: String,
                             creator: PartialUser,
                             owner: PartialUser,
                             followers: List[PartialUser],
                             // Total count of WorkspaceNodes in the workspace.
                             // Optional because some metadata fetches (e.g. blob → workspace lookup)
                             // don't need the count and skip the aggregation.
                             nodeCount: Option[Long] = None,
                             // The id of the workspace's root folder, as stored on the Workspace node.
                             // Absent for a workspace created before the marker existed and not yet
                             // backfilled (#744 Stage 3.5): load its root through rootChildren.
                             rootNodeId: Option[String] = None
)

object WorkspaceMetadata {
  implicit val write: Writes[WorkspaceMetadata] = Json.writes[WorkspaceMetadata]
  implicit val read: Reads[WorkspaceMetadata] = Json.reads[WorkspaceMetadata]

  def fromNeo4jValue(v: Value, creator: DBUser, owner: DBUser, followers: List[DBUser], nodeCount: Option[Long] = None): WorkspaceMetadata = {
    WorkspaceMetadata(
      v.get("id").asString(),
      v.get("name").asString(),
      v.get("isPublic").asBoolean(),
      v.get("tagColor").asString(),
      creator.toPartial,
      owner.toPartial,
      followers.map(_.toPartial),
      nodeCount,
      v.get("rootNodeId").optionally(_.asString())
    )
  }
}

// Workspace-wide totals computed in a single aggregate query, for lazy loading (issue #744).
// Under lazy loading the client never holds the whole tree, so it can't roll these up itself —
// this feeds the summary header (an accurate total at any size) and the "is anything still
// processing?" polling decision. The fields mirror the eager tree's root-node rollup
// (descendantsLeafCount / descendantsNodeCount / descendantsProcessingTaskCount /
// descendantsProcessingLeafCount / descendantsFailedCount) so the two paths can be checked for
// parity.
case class WorkspaceAggregateStats(
  fileCount: Long,            // total files in the workspace
  folderCount: Long,          // total folders, excluding the workspace root folder
  processingTaskCount: Long,  // sum of outstanding extractor tasks across non-failed files
  processingFileCount: Long,  // number of non-failed files with at least one outstanding task
  failedCount: Long           // number of files with at least one failed extraction
)

object WorkspaceAggregateStats {
  implicit val format: Format[WorkspaceAggregateStats] = Json.format[WorkspaceAggregateStats]
}

case class Workspace(id: String,
                     name: String,
                     isPublic: Boolean,
                     tagColor: String,
                     creator: PartialUser,
                     owner: PartialUser,
                     followers: List[PartialUser],
                     rootNode: TreeEntry[WorkspaceEntry])

object Workspace {
  implicit val write: Writes[Workspace] = Json.writes[Workspace]
  implicit val read: Reads[Workspace] = Json.reads[Workspace]

  def fromMetadataAndRootNode(metadata: WorkspaceMetadata, rootNode: TreeEntry[WorkspaceEntry]) =
    Workspace(
      id = metadata.id,
      name = metadata.name,
      isPublic = metadata.isPublic,
      tagColor = metadata.tagColor,
      creator = metadata.creator,
      owner = metadata.owner,
      followers = metadata.followers,
      rootNode = rootNode
    )
}

