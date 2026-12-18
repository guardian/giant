package services.annotations

import java.time.format.DateTimeFormatter
import java.time.{ZoneOffset, ZonedDateTime}
import java.util.UUID
import model.{RichValue, Uri}
import model.annotations._
import model.frontend.{TreeEntry, TreeLeaf, TreeNode}
import model.ingestion.RemoteIngest
import model.user.DBUser
import org.neo4j.driver.{Driver, Record, Value}
import org.neo4j.driver.Values.parameters
import play.api.libs.json.Json
import services.Neo4jQueryLoggingConfig
import services.annotations.Annotations.{AffectedResource, CopyDestination, DeleteItemResult, MoveItemResult}
import utils._
import utils.attempt.{Attempt, ClientFailure, Failure, IllegalStateFailure, NotFoundFailure}

import scala.jdk.CollectionConverters._
import scala.concurrent.ExecutionContext

object Neo4jAnnotations {
  def setupAnnotations(driver: Driver, executionContext: ExecutionContext, queryLoggingConfig: Neo4jQueryLoggingConfig): Either[Failure, Annotations] = {
    val neo4jAnnotations = new Neo4jAnnotations(driver, executionContext, queryLoggingConfig)
    neo4jAnnotations.setup().map(_ => neo4jAnnotations)
  }
}

class Neo4jAnnotations(driver: Driver, executionContext: ExecutionContext, queryLoggingConfig: Neo4jQueryLoggingConfig)
  extends Neo4jHelper(driver, executionContext, queryLoggingConfig) with Annotations {

  import Neo4jHelper._

  implicit val ec: ExecutionContext = executionContext

  override def setup(): Either[Failure, Unit] = {
    for {
      _ <- transaction { tx =>
        tx.run("CREATE CONSTRAINT IF NOT EXISTS FOR (dictionary :Dictionary) REQUIRE dictionary.id IS UNIQUE")
        tx.run("CREATE CONSTRAINT IF NOT EXISTS FOR (workspace :Workspace) REQUIRE workspace.id IS UNIQUE")
        tx.run("CREATE CONSTRAINT IF NOT EXISTS FOR (node :WorkspaceNode) REQUIRE node.id IS UNIQUE")
        tx.run("CREATE CONSTRAINT IF NOT EXISTS FOR (comment :Comment) REQUIRE comment.id IS UNIQUE")
        // WorkspaceNode is looked up by uri (not just id) when deleting a blob. Without this index
        // that lookup is a label scan over every WorkspaceNode on every delete, which dominates the
        // delete cost as the number of workspace items grows. (id is already unique-constrained.)
        tx.run("CREATE INDEX IF NOT EXISTS FOR (node :WorkspaceNode) ON (node.uri)")
        Right(())
      }
    } yield Right(())
  }

  override def getAllWorkspacesMetadata(currentUser: String): Attempt[List[WorkspaceMetadata]] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (workspace :Workspace)
        |WHERE (:User { username: $currentUser })-[:FOLLOWING|OWNS]->(workspace) OR workspace.isPublic
        |MATCH (creator :User)-[:CREATED]->(workspace)<-[:FOLLOWING]-(follower :User)
        |MATCH (owner :User)-[:OWNS]->(workspace)
        |WITH workspace, creator, owner, collect(distinct follower) AS followers
        |RETURN workspace, creator, owner, followers,
        |  COUNT { (workspace)<-[:PART_OF]-() } AS nodeCount
      """.stripMargin,
      parameters(
        "currentUser", currentUser
      )
    ).map { summary =>
      summary.list().asScala.toList.map { r =>
        val workspace = r.get("workspace")
        val creator = DBUser.fromNeo4jValue(r.get("creator"))
        val owner = DBUser.fromNeo4jValue(r.get("owner"))
        val followers = r.get("followers").asList[DBUser](DBUser.fromNeo4jValue(_)).asScala.toList
        val nodeCount = Some(r.get("nodeCount").asLong())

        WorkspaceMetadata.fromNeo4jValue(workspace, creator, owner, followers, nodeCount)
      }
    }
  }

  override def getWorkspaceMetadata(currentUser: String, id: String): Attempt[WorkspaceMetadata] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (workspace :Workspace {id: $id })
        |WHERE (:User { username: $currentUser })-[:FOLLOWING|OWNS]->(workspace) OR workspace.isPublic
        |MATCH (creator :User)-[:CREATED]->(workspace)<-[:FOLLOWING]-(follower :User)
        |MATCH (owner :User)-[:OWNS]->(workspace)
        |WITH workspace, creator, owner, collect(distinct follower) AS followers
        |RETURN workspace, creator, owner, followers,
        |  COUNT { (workspace)<-[:PART_OF]-() } AS nodeCount
      """.stripMargin,
      parameters(
        "currentUser", currentUser,
        "id", id
      )
    ).flatMap { summary =>
      summary.list().asScala.hasKeyOrFailure(
        "workspace",
        NotFoundFailure(s"Workspace $id does not exist")
      ).map { r =>
        val workspace = r.head.get("workspace")
        val creator = DBUser.fromNeo4jValue(r.head.get("creator"))
        val owner = DBUser.fromNeo4jValue(r.head.get("owner"))
        val followers = r.head.get("followers").asList[DBUser](DBUser.fromNeo4jValue(_)).asScala.toList
        val nodeCount = Some(r.head.get("nodeCount").asLong())

        WorkspaceMetadata.fromNeo4jValue(workspace, creator, owner, followers, nodeCount)
      }
    }
  }

  override def getWorkspaceContents(currentUser: String, id: String, remoteIngestsToMixin: List[RemoteIngest] = List.empty): Attempt[TreeEntry[WorkspaceEntry]] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (workspace: Workspace { id: $id })
        |WHERE (:User { username: $currentUser })-[:FOLLOWING|OWNS]->(workspace) OR workspace.isPublic
        |
        |OPTIONAL MATCH (workspace)<-[:PART_OF]-(node :WorkspaceNode)<-[:CREATED]-(nodeCreator :User)
        |
        |OPTIONAL MATCH (node)-[:PARENT]->(parentNode :WorkspaceNode)
        |
        |OPTIONAL MATCH (node)-[:FROM]->(remoteIngest: RemoteIngest)
        |
        |OPTIONAL MATCH (:Resource {uri: node.uri})<-[todo:TODO|PROCESSING_EXTERNALLY]-(:Extractor)
        |RETURN node, nodeCreator, parentNode.id, remoteIngest.url,
        |	count(todo) AS numberOfTodos,
        |	collect(todo)[0].note as note,
        |	EXISTS { (:Resource {uri: node.uri})<-[:EXTRACTION_FAILURE]-(:Extractor) } AS hasFailures
      """.stripMargin,
      parameters(
        "currentUser", currentUser,
        "id", id
      )
    ).map { summary =>
      val rows = summary.list().asScala

      val realEntries = rows.map { r =>
        val node = r.get("node")
        val nodeCreator = DBUser.fromNeo4jValue(r.get("nodeCreator")).toPartial
        val maybeParentNodeId = r.get("parentNode.id").optionally(_.asString())
        val maybeCapturedFromURL = r.get("remoteIngest.url").optionally(_.asString())
        val numberOfTodos = r.get("numberOfTodos").asInt()
        val note = r.get("note").optionally(_.asString())
        val hasFailures = r.get("hasFailures").asBoolean()

        WorkspaceEntry.fromNeo4jValue(node, nodeCreator, maybeParentNodeId, maybeCapturedFromURL, numberOfTodos, note, hasFailures)
      }.toList

      val synthesisedEntries = remoteIngestsToMixin.flatMap(_.asSyntheticEntries(
        (parentFolderId: String, name: String) => {
          realEntries.find { entry =>
            entry.data.maybeParentId.contains(parentFolderId) &&
              entry.name.equalsIgnoreCase(name)
          }.map(_.id)
        }
      ))

      val entries = realEntries ++ synthesisedEntries
      val childrenByParent: Map[String, List[TreeEntry[WorkspaceEntry]]] =
        entries.groupBy(_.data.maybeParentId.getOrElse("noParent"))

      def buildNode(currentEntry: TreeEntry[WorkspaceEntry]): TreeEntry[WorkspaceEntry] = {
        currentEntry match {
          case leaf: TreeLeaf[WorkspaceEntry] => leaf
          case node: TreeNode[WorkspaceEntry] => {
            val children = childrenByParent.getOrElse(node.id, List.empty).map(buildNode)
            node.copy(
              children = children,
              data = node.data match {
                // TODO this probably ought to be achieved single pass of the children list rather than multiple children.map calls (probably a reduce)
                case wNode: WorkspaceNode => wNode.copy(
                  descendantsLeafCount = children.map {
                    case TreeNode(_, _, childNode: WorkspaceNode, _) => childNode.descendantsLeafCount
                    case _: TreeLeaf[WorkspaceEntry] => 1
                    case _ => 0
                  }.sum,
                  descendantsNodeCount = children.map {
                    case TreeNode(_, _, childNode: WorkspaceNode, _) => 1 + childNode.descendantsNodeCount
                    case _: TreeLeaf[WorkspaceEntry] => 0
                    case _ => 0
                  }.sum,
                  descendantsProcessingTaskCount = children.map {
                    case TreeNode(_, _, childNode: WorkspaceNode, _) => childNode.descendantsProcessingTaskCount
                    case leaf: TreeLeaf[WorkspaceEntry] => leaf.data match {
                      case wl: WorkspaceLeaf => wl.processingStage match {
                        case ProcessingStage.Processing(tasksRemaining, _) => tasksRemaining
                        case _ => 0
                      }
                      case _ => 0
                    }
                    case _ => 0
                  }.sum,
                  descendantsProcessingLeafCount = children.map {
                    case TreeNode(_, _, childNode: WorkspaceNode, _) => childNode.descendantsProcessingLeafCount
                    case leaf: TreeLeaf[WorkspaceEntry] => leaf.data match {
                      case wl: WorkspaceLeaf => wl.processingStage match {
                        case ProcessingStage.Processing(_, _) => 1
                        case _ => 0
                      }
                      case _ => 0
                    }
                    case _ => 0
                  }.sum,
                  descendantsFailedCount = children.map {
                    case TreeNode(_, _, childNode: WorkspaceNode, _) => childNode.descendantsFailedCount
                    case leaf: TreeLeaf[WorkspaceEntry] => leaf.data match {
                      case wl: WorkspaceLeaf => wl.processingStage match {
                        case ProcessingStage.Failed => 1
                        case _ => 0
                      }
                      case _ => 0
                    }
                    case _ => 0
                  }.sum
                )
                case _ => node.data
              },
            )
          }
        }
      }

      val root = entries.find(_.data.maybeParentId.isEmpty).get
      buildNode(root)
    }
  }

  override def getBlobUrisInWorkspaceFolder(currentUser: String, workspaceId: String, folderId: String): Attempt[List[String]] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (workspace :Workspace {id: $workspaceId})
        |WHERE (:User {username: $currentUser})-[:FOLLOWING|OWNS]->(workspace) OR workspace.isPublic
        |OPTIONAL MATCH (folder :WorkspaceNode {id: $folderId})-[:PART_OF]->(workspace)
        |WITH folder
        |OPTIONAL MATCH (descendant :WorkspaceNode {type: 'file'})-[:PARENT*0..]->(folder)
        |RETURN folder.type AS folderType, collect(descendant.uri) AS blobUris
      """.stripMargin,
      parameters(
        "currentUser", currentUser,
        "workspaceId", workspaceId,
        "folderId", folderId
      )
    ).flatMap { summary =>
      val rows = summary.list().asScala.toList
      rows match {
        case Nil =>
          Attempt.Left(NotFoundFailure(s"Workspace $workspaceId does not exist"))
        case row :: _ =>
          row.get("folderType").optionally(_.asString()) match {
            case None =>
              Attempt.Left(NotFoundFailure(s"$folderId not found in workspace $workspaceId"))
            case Some("file") =>
              Attempt.Left(ClientFailure(s"$folderId is a leaf, not a node in workspace $workspaceId"))
            case Some(_) =>
              val blobUris = row.get("blobUris").asList[String](_.asString()).asScala.toList
              Attempt.Right(blobUris)
          }
      }
    }
  }

  // === Lazy-loading read primitives (issue #744) ===
  // These additive endpoints let the client fetch a workspace one level at a time. They share the
  // childrenWithStatusClause query fragment below and the buildLazyParentNode helper, which turns a
  // parent's child rows into entries via the existing WorkspaceEntry.fromNeo4jValue.

  // Bind `workspace` if and only if the current user may read it: they follow or own it, or it is
  // public. The same access rule as the eager workspace queries above, shared by all three lazy
  // queries so it can't drift between them.
  private val matchAuthorisedWorkspace: String =
    """MATCH (workspace: Workspace { id: $id })
      |WHERE (:User { username: $currentUser })-[:FOLLOWING|OWNS]->(workspace) OR workspace.isPublic""".stripMargin

  // Which of a folder's children a bounded read returns, and in what order (#744 Stage 3.6). The
  // order has to be total so that the same children come back every time: any child named in
  // $pinnedChildIds first (see getWorkspaceAncestors), then folders before files so a folder cut at
  // the limit keeps its subfolders reachable, then by name, with the unique id as the tie-break.
  private val childOrder: String =
    "child.id IN $pinnedChildIds DESC, child.type = 'file', toLower(child.name), child.id"

  // The MATCHes + RETURN that buildLazyParentNode reads, to assemble a parent folder and its direct
  // children with inline processing status. Shared verbatim by getWorkspaceChildren and
  // getWorkspaceAncestors so their row shape can't drift — buildLazyParentNode consumes both. Expects
  // `workspace` and `parent` to be bound by the clauses prepended to it, and the $maxChildren and
  // $pinnedChildIds parameters.
  //
  // At most $maxChildren children are returned per parent. The limit is applied inside the subquery,
  // before the per-child creator, remote ingest and status lookups, so those are only paid for the
  // children that are returned. Choosing them still reads the type and name of every child, so the
  // cost of the query grows with the size of the folder even though the response does not.
  //
  // childCount is the parent's true number of direct children. It is written as a bare relationship
  // count so that Neo4j answers it from the node's degree without visiting the children.
  private val childrenWithStatusClause: String =
    s"""MATCH (parent)<-[:CREATED]-(parentCreator :User)
      |OPTIONAL MATCH (parent)-[:PARENT]->(parentParent :WorkspaceNode)
      |OPTIONAL MATCH (parent)-[:FROM]->(parentRemoteIngest :RemoteIngest)
      |WITH workspace, parent, parentCreator, parentParent, parentRemoteIngest,
      |     COUNT { (parent)<-[:PARENT]-() } AS childCount
      |OPTIONAL CALL (workspace, parent) {
      |  MATCH (workspace)<-[:PART_OF]-(child :WorkspaceNode)-[:PARENT]->(parent)
      |  RETURN child
      |  ORDER BY $childOrder
      |  LIMIT $$maxChildren
      |}
      |OPTIONAL MATCH (child)<-[:CREATED]-(childCreator :User)
      |OPTIONAL MATCH (child)-[:FROM]->(childRemoteIngest :RemoteIngest)
      |OPTIONAL MATCH (:Resource { uri: child.uri })<-[todo:TODO|PROCESSING_EXTERNALLY]-(:Extractor)
      |RETURN parent, parentCreator, parentParent.id AS parentParentId,
      |       parentRemoteIngest.url AS parentCapturedFromURL,
      |       childCount,
      |       child, childCreator, childRemoteIngest.url AS childCapturedFromURL,
      |       count(todo) AS numberOfTodos,
      |       collect(todo)[0].note AS note,
      |       EXISTS { (:Resource { uri: child.uri })<-[:EXTRACTION_FAILURE]-(:Extractor) } AS hasFailures
      |ORDER BY $childOrder""".stripMargin

  // The id of a workspace's root folder, for a user who may read the workspace.
  //
  // Workspaces created since #744 Stage 3.5 store it on the Workspace node as rootNodeId, so this is
  // an index seek. Older workspaces have no marker until they are backfilled
  // (scripts/neo4j/backfill-workspace-root-node-id.cypher), so for those we fall back to scanning the
  // workspace for its parentless node, which is O(total nodes). The fallback logs every time it finds
  // a root that way: once the backfill has run those logs should stop, and the scan can be deleted.
  private def findRootNodeId(tx: AttemptWrappedTransaction, currentUser: String, workspaceId: String, allowAmbiguousRead: Boolean = false): Attempt[String] = {
    val params = parameters("currentUser", currentUser, "id", workspaceId)
    val notFound = NotFoundFailure(s"Root node for workspace $workspaceId not found")

    tx.run(
      List(
        matchAuthorisedWorkspace,
        """WITH workspace, workspace.rootNodeId AS rootNodeId
          |WHERE rootNodeId IS NULL OR EXISTS {
          |  MATCH (root:WorkspaceNode {id: rootNodeId, type: 'folder'})-[:PART_OF]->(workspace)
          |  WHERE NOT EXISTS { (root)-[:PARENT]->(:WorkspaceNode) }
          |}
          |RETURN rootNodeId""".stripMargin
      ).mkString("\n"),
      params
    ).flatMap { result =>
      result.list().asScala.headOption.map(_.get("rootNodeId").optionally(_.asString())) match {
        case None =>
          // Missing or inaccessible workspace, or a marker that no longer identifies a root.
          Attempt.Left(notFound)

        case Some(Some(rootNodeId)) =>
          Attempt.Right(rootNodeId)

        case Some(None) =>
          tx.run(
            List(
              matchAuthorisedWorkspace,
              """MATCH (workspace)<-[:PART_OF]-(rootNode :WorkspaceNode)
                |WHERE NOT EXISTS { (rootNode)-[:PARENT]->(:WorkspaceNode) }
                |RETURN count(DISTINCT rootNode) AS rootCount,
                |       collect(CASE WHEN rootNode.type = 'folder' THEN rootNode.id END)[0] AS rootNodeId""".stripMargin
            ).mkString("\n"),
            params
          ).flatMap { scanResult =>
            val row = scanResult.single()
            val rootCount = row.get("rootCount").asLong()
            // Preserve legacy reads, but never pick an arbitrary folder for rename, copy or move.
            if (rootCount > 1 && !allowAmbiguousRead) {
              Attempt.Left(IllegalStateFailure(s"Workspace $workspaceId has $rootCount parentless nodes; cannot determine its root"))
            } else {
              row.get("rootNodeId").optionally(_.asString()) match {
                case None => Attempt.Left(notFound)
                case Some(rootNodeId) =>
                  logger.warn(s"Workspace $workspaceId has no rootNodeId: found its root by scanning for parentless nodes ($rootCount found).")
                  Attempt.Right(rootNodeId)
              }
            }
          }
      }
    }
  }

  override def getWorkspaceChildren(currentUser: String, workspaceId: String, maybeNodeId: Option[String], maxChildren: Int, remoteIngestsToMixin: List[RemoteIngest] = List.empty): Attempt[TreeEntry[WorkspaceEntry]] = attemptTransaction { tx =>
    // The parent is always selected by id, an index seek on the WorkspaceNode.id uniqueness
    // constraint. With no node id given the parent is the workspace root, whose id comes from
    // findRootNodeId. Matching the root inline instead, as `parent.id = $nodeId OR NOT
    // (parent)-[:PARENT]->()`, would stop the planner using the id index: it would expand every
    // PART_OF node and filter, making even a single-folder fetch O(total).
    //
    // The type filter rejects file nodes: only folders have children, and without it a file id
    // would come back disguised as an empty folder (buildLazyParentNode builds folder-shaped data).
    val query = List(
      matchAuthorisedWorkspace,
      "MATCH (workspace)<-[:PART_OF]-(parent :WorkspaceNode) WHERE parent.id = $nodeId AND parent.type = 'folder'",
      childrenWithStatusClause
    ).mkString("\n")

    maybeNodeId.fold(findRootNodeId(tx, currentUser, workspaceId, allowAmbiguousRead = true))(Attempt.Right(_)).flatMap { nodeId =>
      tx.run(query, parameters(
        "currentUser", currentUser,
        "id", workspaceId,
        "nodeId", nodeId,
        "maxChildren", Int.box(maxChildren),
        "pinnedChildIds", Array.empty[String]
      ))
    }.flatMap { summary =>
      summary.list().asScala.toList match {
        case Nil =>
          Attempt.Left(NotFoundFailure(s"Folder ${maybeNodeId.getOrElse("<root>")} not found in workspace $workspaceId"))
        case rows =>
          mixInRemoteIngests(tx, buildLazyParentNode(rows, maxChildren), remoteIngestsToMixin)
      }
    }
  }

  // we split this into two steps - first just getting the ids of ancestors and checking access, then the second query to get the children of those ancestors.
  // this improves performance (avoiding a mega cartesian product of path rows x children rows x todo rows)
  // it also means the second query doesn't have to worry about auth, and we can short circuit early if there are
  // no ids found
  override def getWorkspaceAncestors(currentUser: String, workspaceId: String, nodeId: String, maxChildren: Int, remoteIngestsToMixin: List[RemoteIngest] = List.empty): Attempt[List[TreeEntry[WorkspaceEntry]]] = attemptTransaction { tx =>
    // Step 1: confirm the node is visible to this user and get the ordered ancestor ids (root first,
    // excluding the node itself). Walking up the single PARENT chain is O(depth), no fan-out.
    tx.run(
      List(
        matchAuthorisedWorkspace,
        """MATCH (target: WorkspaceNode { id: $nodeId })-[:PART_OF]->(workspace)
          |MATCH path = (target)-[:PARENT*0..]->(root: WorkspaceNode)
          |WHERE NOT (root)-[:PARENT]->(:WorkspaceNode)
          |RETURN [n IN reverse(nodes(path))[0..-1] | n.id] AS ancestorIds""".stripMargin
      ).mkString("\n"),
      parameters(
        "currentUser", currentUser,
        "id", workspaceId,
        "nodeId", nodeId
      )
    ).flatMap { summary =>
      summary.list().asScala.headOption match {
        case None =>
          Attempt.Left(NotFoundFailure(s"Node $nodeId not found in workspace $workspaceId"))

        case Some(row) =>
          val ancestorIds = row.get("ancestorIds").asList[String]((v: Value) => v.asString()).asScala.toList

          if (ancestorIds.isEmpty) {
            // The node is the workspace root — it has no ancestors, and is already loaded.
            Attempt.Right(List.empty[TreeEntry[WorkspaceEntry]])
          } else {
            // Step 2: fetch the direct children (with inline status) of every ancestor in one query.
            // Access is already authorised by step 1 within this transaction, so no re-check needed.
            //
            // Each ancestor's children are bounded like any other read, but the point of this call
            // is to reveal the target, so the child that continues the path is pinned to the front
            // of the order and is returned however far down a large folder it would otherwise sort.
            val onPathChildIds = ancestorIds.tail :+ nodeId
            val childrenQuery = List(
              """MATCH (workspace: Workspace { id: $id })
                |MATCH (workspace)<-[:PART_OF]-(parent :WorkspaceNode)
                |WHERE parent.id IN $parentIds""".stripMargin,
              childrenWithStatusClause
            ).mkString("\n")
            tx.run(
              childrenQuery,
              parameters(
                "id", workspaceId,
                "parentIds", ancestorIds.toArray,
                "maxChildren", Int.box(maxChildren),
                "pinnedChildIds", onPathChildIds.toArray
              )
            ).flatMap { childrenSummary =>
              val rowsByParentId = childrenSummary.list().asScala.toList.groupBy(_.get("parent").get("id").asString())
              // Return one populated TreeNode per ancestor, preserving the root-first order.
              val ancestors = ancestorIds.flatMap(id => rowsByParentId.get(id).map(buildLazyParentNode(_, maxChildren)))
              Attempt.traverse(ancestors)(mixInRemoteIngests(tx, _, remoteIngestsToMixin))
            }
          }
      }
    }
  }

  override def getWorkspaceAggregate(currentUser: String, workspaceId: String): Attempt[WorkspaceAggregateStats] = attemptTransaction { tx =>
    tx.run(
      List(
        matchAuthorisedWorkspace,
        """OPTIONAL MATCH (workspace)<-[:PART_OF]-(node :WorkspaceNode)
          |WITH workspace, node,
          |     node.type AS nodeType,
          |     EXISTS { (:Resource { uri: node.uri })<-[:EXTRACTION_FAILURE]-(:Extractor) } AS hasFailures,
          |     count { (:Resource { uri: node.uri })<-[:TODO|PROCESSING_EXTERNALLY]-(:Extractor) } AS numberOfTodos
          |RETURN workspace.id AS workspaceId,
          |       count(CASE WHEN nodeType = 'file' THEN node END) AS fileCount,
          |       count(CASE WHEN nodeType = 'folder' THEN node END) AS folderCount,
          |       sum(CASE WHEN nodeType = 'file' AND hasFailures THEN 1 ELSE 0 END) AS failedCount,
          |       sum(CASE WHEN nodeType = 'file' AND NOT hasFailures THEN numberOfTodos ELSE 0 END) AS processingTaskCount,
          |       sum(CASE WHEN nodeType = 'file' AND NOT hasFailures AND numberOfTodos > 0 THEN 1 ELSE 0 END) AS processingFileCount""".stripMargin
      ).mkString("\n"),
      parameters(
        "currentUser", currentUser,
        "id", workspaceId
      )
    ).flatMap { summary =>
      summary.list().asScala.headOption match {
        case None =>
          Attempt.Left(NotFoundFailure(s"Workspace $workspaceId does not exist"))

        case Some(row) =>
          // The query counts the root folder among the folders; the eager tree's rollup
          // (descendantsNodeCount) excludes it, so subtract it here to keep the two in parity.
          val folderCountExcludingRoot = math.max(row.get("folderCount").asLong() - 1L, 0L)
          Attempt.Right(WorkspaceAggregateStats(
            fileCount = row.get("fileCount").asLong(),
            folderCount = folderCountExcludingRoot,
            processingTaskCount = row.get("processingTaskCount").asLong(),
            processingFileCount = row.get("processingFileCount").asLong(),
            failedCount = row.get("failedCount").asLong()
          ))
      }
    }
  }

  // Assemble a parent folder (a lazy TreeNode) and its direct children from a group of query rows
  // that share the same parent. The parent's own data comes from the first row; children come from
  // every row with a non-null child. Roll-up counts stay 0 — the client computes them where a
  // subtree is fully loaded and shows "counts pending" otherwise (issue #744).
  //
  // The rows hold at most maxChildren children, so the node also says how many children the folder
  // really has and whether these are all of them. The client must not treat a folder as loaded
  // when they are not.
  private def buildLazyParentNode(rows: List[Record], maxChildren: Int): TreeNode[WorkspaceEntry] = {
    val firstRow = rows.head
    val childCount = firstRow.get("childCount").asLong()
    val parentValue = firstRow.get("parent")
    val parentId = parentValue.get("id").asString()
    val parentCreator = DBUser.fromNeo4jValue(firstRow.get("parentCreator")).toPartial
    val maybeParentParentId = firstRow.get("parentParentId").optionally(_.asString())

    // A child with no creator is dropped, matching the eager query which couples node and creator.
    // WorkspaceEntry.fromNeo4jValue produces exactly the flat entry lazy loading needs: a child
    // folder becomes a TreeNode with empty children (a placeholder the client fetches on expand, so
    // it still behaves structurally like a folder — drop target, context menu, stable sort), and a
    // child file becomes a leaf carrying its processing status inline.
    val children: List[TreeEntry[WorkspaceEntry]] =
      rows.filter(r => !r.get("child").isNull && !r.get("childCreator").isNull).map { r =>
        WorkspaceEntry.fromNeo4jValue(
          r.get("child"),
          DBUser.fromNeo4jValue(r.get("childCreator")).toPartial,
          Some(parentId),
          r.get("childCapturedFromURL").optionally(_.asString()),
          r.get("numberOfTodos").asInt(),
          r.get("note").optionally(_.asString()),
          r.get("hasFailures").asBoolean()
        )
      }

    TreeNode[WorkspaceEntry](
      id = parentId,
      name = parentValue.get("name").asString(),
      data = WorkspaceNode(
        addedBy = parentCreator,
        addedOn = parentValue.get("addedOn").optionally(_.asLong()),
        maybeParentId = maybeParentParentId,
        // Populated for parity with the eager query: the client merge adopts the parent's fresh
        // data, so leaving this out would wipe a captured folder's URL when it is refreshed.
        maybeCapturedFromURL = firstRow.get("parentCapturedFromURL").optionally(_.asString()),
        descendantsLeafCount = 0,
        descendantsNodeCount = 0,
        descendantsProcessingTaskCount = 0,
        descendantsProcessingLeafCount = 0,
        descendantsFailedCount = 0,
        childCount = Some(childCount),
        childrenComplete = Some(childCount <= maxChildren)
      ),
      children = children
    )
  }

  // Add the placeholders for in-progress Capture from URL jobs to a folder read by the lazy reads,
  // as getWorkspaceContents does for the whole tree (#744 Stage 4a). Without them a client that
  // refreshes one folder would lose the placeholders the whole-tree load had put there.
  //
  // A job captures into a folder named after its title, inside the folder the user chose. The
  // placeholders are one leaf per unfinished task, and they sit in that title folder. So for the
  // folder being read there are two cases, matching where the whole-tree load puts them:
  //  - It is the folder the user chose and nothing in it has the job's title yet: it gains a
  //    stand-in title folder holding the task leaves. That folder is not in the database, so its
  //    children come with it and it is marked complete; there is nothing more to fetch for it.
  //  - It is the title folder itself: it gains the task leaves directly.
  //
  // The name check for the first case asks the database, not the children already read, because a
  // folder over the limit may hold the title folder beyond the cut.
  private def mixInRemoteIngests(tx: AttemptWrappedTransaction, folder: TreeNode[WorkspaceEntry], remoteIngests: List[RemoteIngest]): Attempt[TreeEntry[WorkspaceEntry]] = {
    val capturedIntoFolder = remoteIngests.filter(_.parentFolderId == folder.id)
    val capturedAsFolder = remoteIngests.filter { job =>
      folder.data.maybeParentId.contains(job.parentFolderId) && folder.name.equalsIgnoreCase(job.title)
    }

    val existingNamesToIds: Attempt[List[(String, String)]] =
      if (capturedIntoFolder.isEmpty) {
        Attempt.Right(List.empty)
      } else {
        tx.run(
          """MATCH (child :WorkspaceNode)-[:PARENT]->(:WorkspaceNode { id: $folderId })
            |WHERE toLower(child.name) IN $titles
            |RETURN child.name AS name, child.id AS id
            |ORDER BY id""".stripMargin,
          parameters("folderId", folder.id, "titles", capturedIntoFolder.map(_.title.toLowerCase).toArray)
        ).map(_.list().asScala.toList.map(r => r.get("name").asString() -> r.get("id").asString()))
      }

    existingNamesToIds.map[TreeEntry[WorkspaceEntry]] { namesToIds =>
      val standInFolders = capturedIntoFolder.flatMap { job =>
        val entries = job.asSyntheticEntries((_, title) => namesToIds.collectFirst { case (name, id) if name.equalsIgnoreCase(title) => id })
        val taskLeaves = entries.collect { case leaf: TreeLeaf[WorkspaceEntry] => leaf }
        entries.collect {
          case TreeNode(id, name, data: WorkspaceNode, _) =>
            TreeNode[WorkspaceEntry](id, name, data.copy(childCount = Some(taskLeaves.size.toLong), childrenComplete = Some(true)), taskLeaves)
        }
      }
      val taskLeaves = capturedAsFolder.flatMap(_.asSyntheticEntries((_, _) => Some(folder.id)))
      val placeholders = standInFolders ++ taskLeaves

      folder.data match {
        case data: WorkspaceNode if placeholders.nonEmpty =>
          folder.copy(
            // childCount stays the number of children the response describes, placeholders included
            data = data.copy(childCount = data.childCount.map(_ + placeholders.size)),
            children = folder.children ++ placeholders
          )
        case _ => folder
      }
    }
  }

  override def insertWorkspace(username: String, id: String, name: String, isPublic: Boolean, tagColor: String): Attempt[Unit] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (u: User {username: $username})
        |CREATE (w: Workspace {id: $id, name: $name, isPublic: $isPublic, tagColor: $tagColor, rootNodeId: $rootFolderId})
        |CREATE (w)<-[:CREATED]-(u)
        |CREATE (w)<-[:FOLLOWING]-(u)
        |CREATE (w)<-[:OWNS]-(u)
        |
        |CREATE (u)-[:CREATED]->(f: WorkspaceNode {id: $rootFolderId, name: $name, type: 'folder'})-[:PART_OF]->(w)
        |
      """.stripMargin,
      parameters(
        "username", username,
        "id", id,
        "rootFolderId", UUID.randomUUID().toString,
        "name", name,
        "isPublic", Boolean.box(isPublic),
        "tagColor", tagColor
      )
    ).flatMap {
      case r if r.consume().counters().nodesCreated() == 0 =>
        Attempt.Left(IllegalStateFailure("Did not create new workspace"))
      case _ =>
        Attempt.Right(())
    }
  }

  override def updateWorkspaceFollowers(currentUser: String, id: String, followers: List[String]): Attempt[Unit] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (workspace :Workspace {id: $workspaceId})<-[:OWNS]-(owner :User {username: $username})
        |
        |OPTIONAL MATCH (existingFollower :User)-[existingFollow :FOLLOWING]->(workspace)
        |  WHERE existingFollower.username <> owner.username
        |
        |OPTIONAL MATCH (newFollower :User)
        |  WHERE newFollower.username IN $followers
        |
        |DELETE existingFollow
        |
        |// Use unwind to correctly handle an empty array of followers
        |WITH workspace, collect(newFollower) as newFollowers
        |UNWIND newFollowers as newFollower
        |  MERGE (newFollower)-[:FOLLOWING]->(workspace)
      """.stripMargin,
      parameters(
        "workspaceId", id,
        "username", currentUser,
        "followers", followers.toArray
      )
    ).map(_.consume()).flatMap {
      case r if r.counters().relationshipsCreated() != followers.length =>
        Attempt.Left(IllegalStateFailure(s"Error when updating workspace followers, unexpected relationships created ${r.counters().relationshipsCreated()}"))
      case _ =>
        Attempt.Right(())
    }
  }

  override def updateWorkspaceIsPublic(currentUser: String, id: String, isPublic: Boolean): Attempt[Unit] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (workspace :Workspace {id: $workspaceId})<-[:OWNS]-(owner :User {username: $username})
        |
        |SET workspace.isPublic = $isPublic
        |
      """.stripMargin,
      parameters(
        "workspaceId", id,
        "username", currentUser,
        "isPublic", Boolean.box(isPublic)
      )
    ).map(_.consume()).flatMap {
      case r if r.counters().propertiesSet() != 1 =>
        Attempt.Left(IllegalStateFailure(s"Error when updating workspace isPublic, unexpected properties set ${r.counters().propertiesSet()}"))
      case _ =>
        Attempt.Right(())
    }
  }

  override def updateWorkspaceName(currentUser: String, id: String, name: String): Attempt[Unit] = attemptTransaction { tx =>
    findRootNodeId(tx, currentUser, id).flatMap { rootNodeId =>
      tx.run(
        """
          |MATCH (rootNode :WorkspaceNode {id: $rootNodeId})-[:PART_OF]->(workspace :Workspace {id: $workspaceId})<-[:OWNS]-(owner :User {username: $username})
          |
          |SET workspace.name = $name
          |SET rootNode.name = $name
        """.stripMargin,
        parameters(
          "workspaceId", id,
          "rootNodeId", rootNodeId,
          "name", name,
          "username", currentUser
        )
      )
    }.map(_.consume()).flatMap {
      case r if r.counters().propertiesSet() != 2 =>
        Attempt.Left(IllegalStateFailure(s"Error when updating workspace name, unexpected properties set ${r.counters().propertiesSet()}"))
      case _ =>
        Attempt.Right(())
    }
  }

  override def updateWorkspaceOwner(currentUser: String, id: String, owner: String): Attempt[Unit] = attemptTransaction { tx =>
    val query = """
                  MATCH (user: User { username: $username})
                  |MATCH (newOwner: User { username: $owner})
                  |MATCH (workspace: Workspace {id:$workspaceId} )<-[ownsRelationship:OWNS]-(currentOwner:User)
                  |WHERE (:Permission {name: "CanPerformAdminOperations"})<-[:HAS_PERMISSION]-(user)
                  |CREATE (workspace)<-[:FOLLOWING]-(newOwner)
                  |CREATE (workspace)<-[:OWNS]-(newOwner)
                  |DELETE ownsRelationship
      """.stripMargin
    tx.run(
      query,
      parameters(
        "workspaceId", id,
        "owner", owner,
        "username", currentUser
      )
    ).map(_.consume()).flatMap {
      case r if r.counters().relationshipsCreated() != 2 =>
        Attempt.Left(IllegalStateFailure(s"Error when updating workspace owner, unexpected properties set ${r.counters().propertiesSet()}"))
      case _ =>
        Attempt.Right(())
    }
  }

  override def deleteWorkspace(currentUser: String, workspace: String): Attempt[Unit] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (user: User { username: $username })
        |MATCH (workspace: Workspace {id: $workspaceId})<-[:OWNS]-(u:User)
        |WHERE u.username = $username OR (workspace.isPublic and (:Permission {name: "CanPerformAdminOperations"})<-[:HAS_PERMISSION]-(user))
        |MATCH (workspace)<-[:PART_OF]-(node: WorkspaceNode)
        |
        |DETACH DELETE node
        |DETACH DELETE workspace
      """.stripMargin,
      parameters(
        "workspaceId", workspace,
        "username", currentUser
      )
    ).map(_.consume()).flatMap {
      case r if r.counters().nodesDeleted() < 1 =>
        Attempt.Left(IllegalStateFailure("Failed to delete workspace"))
      case _ =>
        Attempt.Right(())
    }
  }

  private def addFolder(tx: AttemptWrappedTransaction, currentUser: String, workspaceId: String, parentFolderId: String, folderName: String): Attempt[String] = {
    tx.run(
      """
        |MATCH (p :WorkspaceNode {id: $parentFolderId})-[:PART_OF]->(w: Workspace {id: $workspaceId})
        |MATCH (currentUser :User {username: $currentUser})
        |  WHERE (currentUser)-[:FOLLOWING]->(w) OR w.isPublic
        |
        |CREATE (f :WorkspaceNode {id: $folderId, name: $folderName, type: 'folder', addedOn: $addedOn})
        |CREATE (f)-[:PARENT]->(p)
        |CREATE (f)-[:PART_OF]->(w)
        |CREATE (f)<-[:CREATED]-(currentUser)
        |
        |RETURN f
      """.stripMargin,
      parameters(
        "workspaceId", workspaceId,
        "parentFolderId", parentFolderId,
        "currentUser", currentUser,
        "folderId", UUID.randomUUID.toString,
        "folderName", folderName,
        "addedOn", Long.box(System.currentTimeMillis())
      )
    ).map(_.list().asScala.headOption).flatMap {
      case None =>
        // This is the expected failure case on lack of permissions.
        // But we return a 404 to not leak information to the client
        Attempt.Left(NotFoundFailure("Could not find node to create folder at"))
      case Some(r) =>
        Attempt.Right(r.get("f").get("id").asString())
    }
    }

  override def addFolder(currentUser: String, workspaceId: String, parentFolderId: String, folderName: String): Attempt[String] = attemptTransaction {  tx =>
    addFolder(tx, currentUser, workspaceId, parentFolderId, folderName)
  }

  // Checks for a folder with the given name under the given parent folder, returning its ID if found.
  // If there are multiple folders with the same name, return the first
  private def getFolder(tx: AttemptWrappedTransaction, workspaceId: String, parentFolderId: String, folderName: String): Attempt[String] = {
    tx.run(
      """
      | MATCH  (parentFolder :WorkspaceNode {id: $parentFolderId})-[:PART_OF]->(w: Workspace {id: $workspaceId})
      | MATCH  (folder :WorkspaceNode {name: $folderName, type: 'folder'})-[:PARENT]->(parentFolder)
      | RETURN folder
      """.stripMargin,
      parameters(
        "workspaceId", workspaceId,
        "parentFolderId", parentFolderId,
        "folderName", folderName
      )
    ).flatMap { case r =>
      val records = r.list().asScala
      if (records.isEmpty) {
        Attempt.Left(NotFoundFailure("Could not find folder"))
      } else {
        Attempt.Right(records.head.get("folder").get("id").asString())
      }
    }
  }

  override def addOrGetFolder(currentUser: String, workspaceId: String, parentFolderId: String, folderName: String): Attempt[String] = attemptTransaction {  tx =>
    getFolder(tx, workspaceId, parentFolderId, folderName).recoverWith {
      case _: NotFoundFailure =>
        addFolder(tx, currentUser, workspaceId, parentFolderId, folderName)
    }
  }

  override def addResourceToWorkspaceFolder(currentUser: String, fileName: String, uri: Uri, size: Option[Long], mimeType: Option[String], icon: String, workspaceId: String, folderId: String, nodeId: String): Attempt[String] = attemptTransaction { tx =>
    val sizePart = if (size.isDefined) ", size: $size" else ""
    val mimeTypePart = if(mimeType.isDefined) ", mimeType: $mimeType" else ""

    val params = List(
      "parentFolderId", folderId,
      "workspaceId", workspaceId,
      "currentUser", currentUser,
      "fileId", nodeId,
      "fileName", fileName,
      "icon", icon,
      "blobUri", uri.value,
      "addedOn", Long.box(System.currentTimeMillis())
    ) ++ size.map(v => List("size", Long.box(v))).getOrElse(Nil) ++ mimeType.map(v => List("mimeType", v)).getOrElse(Nil)

    tx.run(
      s"""
         |MATCH (parentNode: WorkspaceNode {id: $$parentFolderId})
         |  WHERE parentNode.type = 'folder'
         |
         |MATCH (parentNode)-[:PART_OF]->(workspace: Workspace {id: $$workspaceId})<-[:FOLLOWING]-(user: User)
         |  WHERE user.username = $$currentUser OR workspace.isPublic
         |WITH DISTINCT parentNode, workspace
         |
         |MATCH (currentUser:User {username: $$currentUser})
         |
         |CREATE (file: WorkspaceNode {id: $$fileId, name: $$fileName, type: 'file', icon: $$icon, uri: $$blobUri, addedOn: $$addedOn$sizePart$mimeTypePart})
         |
         |CREATE (file)<-[:CREATED]-(currentUser)
         |CREATE (file)-[:PARENT]->(parentNode)
         |CREATE (file)-[:PART_OF]->(workspace)
         |
         |RETURN file
      """.stripMargin,
      parameters(
        params:_*
      )
    ).map(_.list().asScala.headOption).flatMap {
      case None =>
        Attempt.Left(IllegalStateFailure("Did not create new workspace resource"))
      case Some(r) =>
        Attempt.Right(r.get("file").get("id").asString())
    }
  }

  override def renameWorkspaceItem(currentUser: String, workspaceId: String, itemId: String, name: String): Attempt[Unit] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (item: WorkspaceNode {id: $itemId})-[:PART_OF]->(workspace: Workspace {id: $workspaceId})<-[:FOLLOWING]-(user: User)
        |  WHERE user.username = $currentUser OR workspace.isPublic
        |
        |SET item.name = $name
      """.stripMargin,
      parameters(
        "currentUser", currentUser,
        "workspaceId", workspaceId,
        "itemId", itemId,
        "name", name
      )
    ).map(_.consume()).flatMap {
      case r if r.counters().propertiesSet() == 0 =>
        Attempt.Left(IllegalStateFailure("Failed to change item name"))
      case _ =>
        Attempt.Right(())
    }
  }

  // The destination for a copy or move that names a workspace but no folder. The write that follows
  // makes its own access check.
  private def getWorkspaceRootNodeId(currentUser: String, workspaceId: String): Attempt[String] = attemptTransaction { tx =>
    findRootNodeId(tx, currentUser, workspaceId)
  }

  def getCopyDestination(user: String, workspaceId: String, newWorkspaceId: Option[String], newParentId: Option[String]): Attempt[CopyDestination] = {
    (newWorkspaceId, newParentId) match {
      case (None, None) => Attempt.Left(ClientFailure("Must supply at least one of newWorkspaceId or newParentId"))
      case (Some(newWorkspaceId), None) =>
        getWorkspaceRootNodeId(user, newWorkspaceId).map(id => CopyDestination(newWorkspaceId, id))
      case (None, Some(newParentId)) => Attempt.Right(CopyDestination(workspaceId, newParentId))
      case (Some(newWorkspaceId), Some(newParentId)) => Attempt.Right(CopyDestination(newWorkspaceId, newParentId))
    }
  }

  private def moveToRootOfNewWorkspace(currentUser: String, workspaceId: String, itemId: String, newWorkspaceId: String): Attempt[MoveItemResult] = {
    for {
      rootNodeId <- getWorkspaceRootNodeId(currentUser, newWorkspaceId)
      moveItemResult <- move(currentUser, workspaceId, itemId, newWorkspaceId, newParentId = rootNodeId)
    } yield moveItemResult
  }

  private def move(currentUser: String, workspaceId: String, itemId: String, newWorkspaceId: String, newParentId: String): Attempt[MoveItemResult] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (:WorkspaceNode)<-[oldParentLink:PARENT]-(item: WorkspaceNode {id: $itemId})-[:PART_OF]->(oldWorkspace: Workspace {id: $workspaceId})
        |  WHERE (:User { username: $currentUser })-[:FOLLOWING]->(oldWorkspace) OR oldWorkspace.isPublic
        |
        |MATCH (newParent :WorkspaceNode {id: $newParentId})-[:PART_OF]->(newWorkspace :Workspace {id: $newWorkspaceId})
        |  WHERE (:User { username: $currentUser })-[:FOLLOWING]->(newWorkspace) OR newWorkspace.isPublic
        |
        |WITH oldParentLink, oldWorkspace, newParent, newWorkspace, item, EXISTS { (newParent)-[:PARENT*0..]->(item) } as isNewParentDescendantOfItem
        |  WHERE isNewParentDescendantOfItem = false
        |
        |  // The zero-length lower bound on the path matches the item itself as well
        |  // https://neo4j.com/docs/developer-manual/3.3/cypher/clauses/match/#zero-length-paths
        |  MATCH (itemAndItsDescendants :WorkspaceNode)-[:PARENT*0..]->(item)
        |
        |  // we only want to delete and re-create PART_OF links if we're moving between workspaces
        |  OPTIONAL MATCH (:Workspace)<-[oldPartOfLinks:PART_OF]-(itemAndItsDescendants)
        |    WHERE oldWorkspace <> newWorkspace
        |
        |  DELETE oldPartOfLinks
        |  DELETE oldParentLink
        |  MERGE (itemAndItsDescendants)-[:PART_OF]->(newWorkspace)
        |  MERGE (item)-[:PARENT]->(newParent)
        |  RETURN itemAndItsDescendants
      """.stripMargin,
      parameters(
        "currentUser", currentUser,
        "workspaceId", workspaceId,
        "itemId", itemId,
        "newWorkspaceId", newWorkspaceId,
        "newParentId", newParentId
      )
    ).flatMap { statementResult =>
      val records = statementResult.list().asScala.toList
      val entriesMoved = records.map(_.get("itemAndItsDescendants"))
      val resourcesMoved = entriesMoved.flatMap(AffectedResource.fromNeo4jValue)
      val counters = statementResult.consume().counters()
      val relationshipsCreated = counters.relationshipsCreated()
      val relationshipsDeleted = counters.relationshipsDeleted()

      if (entriesMoved.isEmpty) {
        // checking r.single().get("isNewParentDescendantOfItem").asBoolean() would be helpful for reporting the
        // cause of the error, but because of the WITH/WHERE we get an empty result set if it's true
        Attempt.Left(NotFoundFailure("Could not find node to move or destination node"))
      } else if (relationshipsCreated != relationshipsDeleted) {
        Attempt.Left(
          IllegalStateFailure(s"Failed to move item. $relationshipsCreated relationships created and $relationshipsDeleted deleted, so change was rolled back.")
        )
      } else {
        entriesMoved.foreach(entryMoved => {
          logger.info(s"Moved workspace item ${entryMoved.get("name")} with id ${entryMoved.get("id")} from workspace $workspaceId to workspace $newWorkspaceId under new parent $newParentId. $relationshipsCreated relationships created and $relationshipsDeleted deleted")
        })
        Attempt.Right(MoveItemResult(resourcesMoved))
      }
    }
  }

  def moveWorkspaceItem(currentUser: String, workspaceId: String, itemId: String, newWorkspaceId: Option[String], newParentId: Option[String]): Attempt[MoveItemResult] = {
    (newWorkspaceId, newParentId) match {
      case (None, None) => Attempt.Left(ClientFailure("Must supply at least one of newWorkspaceId or newParentId"))
      case (Some(newWorkspaceId), None) => moveToRootOfNewWorkspace(currentUser, workspaceId, itemId, newWorkspaceId)
      case (None, Some(newParentId)) => move(currentUser, workspaceId, itemId, workspaceId, newParentId)
      case (Some(newWorkspaceId), Some(newParentId)) => move(currentUser, workspaceId, itemId, newWorkspaceId, newParentId)
    }
  }

  def deleteWorkspaceItem(currentUser: String, workspaceId: String, itemId: String): Attempt[DeleteItemResult] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (item: WorkspaceNode {id: $itemId})-[:PART_OF]->(workspace:Workspace {id: $workspaceId})<-[:FOLLOWING]-(user: User)
        | WHERE user.username = $currentUser OR workspace.isPublic
        |
        |OPTIONAL MATCH (child: WorkspaceNode)-[:PARENT*]->(item)
        |WITH child, item, { id: item.id, uri: item.uri } as removedItem, { id: child.id, uri: child.uri } as removedChild
        |
        |DETACH DELETE child, item
        |RETURN removedItem, removedChild
        |""".stripMargin,
      parameters(
        "currentUser", currentUser,
        "workspaceId", workspaceId,
        "itemId", itemId
      )
    ).flatMap { result =>

      val entries = result.list().asScala.toList

      result match {
        case r if r.consume().counters().nodesDeleted() < 1 =>
          Attempt.Left(IllegalStateFailure("Failed to delete item"))

        case _ =>
          val removedItems = entries.head.get("removedItem") +: entries.map(_.get("removedChild"))
          val removedResources = removedItems.flatMap(AffectedResource.fromNeo4jValue)

          Attempt.Right(DeleteItemResult(removedResources))
      }
    }
  }

  override def postComment(currentUser: String, uri: Uri, text: String, anchor: Option[CommentAnchor]): Attempt[Unit] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (u :User {username: $currentUser})
        |MATCH (r :Resource {uri: $uri})
        |CREATE (c: Comment {id: $id, postedAt: $postedAt, text: $text, anchor: $anchor})-[:POSTED_ON]->(r)
        |CREATE (c)-[:POSTED_BY]->(u)
      """.stripMargin,
      parameters(
        "currentUser", currentUser,
        "id", UUID.randomUUID().toString,
        "postedAt", Long.box(System.currentTimeMillis()),
        "text", text,
        "uri", uri.value,
        "anchor", anchor.map { a => Json.stringify(Json.toJson(a)) }.orNull
      )
    ).map(_.consume()).flatMap {
      case r if r.counters().nodesCreated() == 0 =>
        Attempt.Left(IllegalStateFailure("Failed to insert new comment"))
      case _ =>
        Attempt.Right(())
    }
  }

  override def getComments(uri: Uri): Attempt[List[Comment]] = attemptTransaction { tx =>
    tx.run(
      """
        MATCH (:Resource {uri: $uri})<-[:POSTED_ON]-(c:Comment)-[:POSTED_BY]->(u: User)
        RETURN c, u
      """.stripMargin,
      parameters(
        "uri",uri.value
      )
    ).map { summary =>
      val records = summary.list().asScala.toList
      records.map { r =>
        val userValue = r.get("u")
        val pUser = DBUser.fromNeo4jValue(userValue).toPartial

        val commentValue = r.get("c")

        Comment.fromNeo4jValue(commentValue, pUser)
      }
    }
  }

  override def deleteComment(currentUser: String, commentId: String): Attempt[Unit] = attemptTransaction { tx =>
    tx.run(
      """
        |MATCH (c: Comment {id: $commentId})-[:POSTED_BY]->(u: User {username: $currentUser})
        |DETACH DELETE (c)
        |RETURN u
      """.stripMargin,
      parameters(
        "currentUser", currentUser,
        "commentId", commentId
      )
    ).flatMap { summary =>
      val dbUser = summary.list().asScala.headOption.map(v => DBUser.fromNeo4jValue(v.get("u")))
      (dbUser, summary) match {
        case (None, _) =>
          Attempt.Left(NotFoundFailure("Not found"))
        case (Some(_), r) if r.consume().counters().nodesDeleted() != 1 =>
          Attempt.Left(IllegalStateFailure("Failed to delete comment"))
        case _ =>
          Attempt.Right(())
      }
    }
  }

  override def getBlobOwners(blobUri: String): Attempt[Set[String]] = attemptTransaction { tx =>
    tx.run(
      """
        | MATCH (b:Blob:Resource {uri: $blob})-[r:PARENT*]->(c:Collection)
        | RETURN DISTINCT c.createdBy AS owner
        """.stripMargin,
      parameters(
        "blob", blobUri
      )
    ).map { result =>
      result.list.asScala.map(_.get("owner").asString()).toSet
    }
  }

}
