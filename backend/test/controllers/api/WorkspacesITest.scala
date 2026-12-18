package controllers.api

import com.dimafeng.testcontainers.lifecycle.and
import com.dimafeng.testcontainers.scalatest.TestContainersForAll
import com.dimafeng.testcontainers.{ElasticsearchContainer, Neo4jContainer}
import model.annotations.{ProcessingStage, Workspace, WorkspaceEntry, WorkspaceLeaf, WorkspaceMetadata, WorkspaceNode}
import model.frontend.{TreeEntry, TreeLeaf, TreeNode}
import org.apache.pekko.util.Timeout
import org.neo4j.driver.Values.parameters
import org.scalatest._
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.time.{Millis, Seconds, Span}
import org.testcontainers.lifecycle.Startables
import play.api.test.FakeRequest
import org.joda.time.DateTime
import services.Neo4jQueryLoggingConfig
import services.annotations.Neo4jAnnotations
import services.ingestion.Neo4jRemoteIngestStore
import test.PlayHelpers.status
import test.integration.Helpers._
import test.integration._

import java.nio.file.{Files, Path}
import java.util.UUID
import java.util.concurrent.TimeUnit
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.Using
import utils.attempt.AttemptAwait._

class WorkspacesITest extends AnyFunSuite
  with TestContainersForAll
  with ElasticSearchTestContainer
  with Neo4jTestContainer
  with BeforeAndAfterEach
  with BeforeAndAfterAll
  with OptionValues
  with Inside {

  final implicit override def patience: PatienceConfig = PatienceConfig(Span(30, Seconds), Span(250, Millis))

  final implicit def executionContext: ExecutionContext = ExecutionContext.global

  final implicit val timeout: Timeout = Timeout(10, TimeUnit.SECONDS)

  var paulWorkspace: MinimalWorkspace = _
  var itemIds: ItemIds = _
  implicit var userControllers: Map[String, Controllers] = _
  var elasticsearchTestService: ElasticsearchTestService = _
  var neo4jTestService: Neo4jTestService = _

  override type Containers = Neo4jContainer and ElasticsearchContainer

  override def startContainers(): Containers = {
    val elasticContainer = createElasticSearchContainer()
    val neo4jContainer = createNeo4jContainer()
    Startables.deepStart(elasticContainer, neo4jContainer).join()
    val url = s"http://${elasticContainer.container.getHttpHostAddress}"

    elasticsearchTestService = new ElasticsearchTestService(url)
    neo4jTestService = new Neo4jTestService(neo4jContainer.container.getBoltUrl)

    // We keep all the instance vars inside the test class,
    // so that Helpers can be an immutable object of functions.
    // I think this means that if we did try and run the tests in parallel by
    // extending ParallelTestExecution, scalatest's trick of creating one instance
    // per test (http://doc.scalatest.org/3.0.1-2.12/org/scalatest/OneInstancePerTest.html)
    // would work to isolate mutable variables between tests.
    // Whereas with instance vars inside the Helpers library, I suspect they
    // would've ended up shared between test instances (since it's a static object, not
    // instantiated each time WorkspaceITest is instantiated).
    userControllers = setupUserControllers(
      usernames = Set("paul", "barry", "jimmy"),
      neo4jTestService.neo4jDriver,
      elasticsearch = elasticsearchTestService
    )

    neo4jContainer and elasticContainer
  }

  override def afterAll(): Unit = {
    super.afterAll()
  }

  override def beforeEach(): Unit = {
    super.beforeEach()

    neo4jTestService.deleteAllNeo4jNodes()
    elasticsearchTestService.resetIndices()

    asUser("paul") { implicit controllers =>
      paulWorkspace = createWorkspace("paul-workspace", isPublic = false)

      createIngestion(
        collectionName = "e2e-test-paul",
        ingestionName = "source"
      )

      itemIds = buildTree("e2e-test-paul", "source", paulWorkspace)
    }
  }

  private def assertUnchangedFolderF(f: TreeEntry[WorkspaceEntry]): Assertion = {
    insideNode(f) { node =>
      node.name should be("f")
      node.id should be(itemIds.f)
      node.data.addedBy.username should be("paul")
      node.children.length should be(4)

      // We use a mixture of names and ids to look up nodes,
      // to verify that both those things are working correctly.
      // .value fails the test if the result is a None
      val `f/1.txt` = node.children.find(_.name == "f-1.txt").value
      val `f/2.txt` = node.children.find(_.id == itemIds.`f/2.txt`.nodeId).value
      `f/1.txt` shouldBe a[TreeLeaf[_]]
      `f/2.txt` shouldBe a[TreeLeaf[_]]
      val `f/g` = node.children.find(_.name == "f/g").value
      val `f/h` = node.children.find(_.id == itemIds.`f/h`).value

      insideNode(`f/g`) { node =>
        node.data.maybeParentId should contain(itemIds.f)
        node.children.length should be(2)
        node.children.exists(_.name == "f-g-1.txt") should be(true)
        node.children.exists(_.name == "f-g-2.txt") should be(true)
      }
      insideNode(`f/h`) { node =>
        node.data.maybeParentId should contain(itemIds.f)
        node.children.length should be(1)
        node.children.exists(_.name == "f-h-1.txt") should be(true)
      }
    }
  }

  private def assertUnchangedPaulWorkspace(paulWorkspace: Workspace): Assertion = {
    paulWorkspace.id should be(paulWorkspace.id)
    insideNode(paulWorkspace.rootNode) { node =>
      node.name should be("paul-workspace")
      node.children.length should be(2)
      val `1.txt` = node.children.find(_.name == "root-1.txt").value
      `1.txt` shouldBe a[TreeLeaf[_]]
      val f = node.children.find(_.name == "f").value
      assertUnchangedFolderF(f)
    }
  }

  test("is paulWorkspace set up as expected") {
    asUser("paul") { implicit controllers =>
      var paulWorkspaceFromApi = getWorkspace(paulWorkspace.id)
      assertUnchangedPaulWorkspace(paulWorkspaceFromApi)

      // Add another folder to check it gets cleared out between tests
      createWorkspaceFolderAssertingSuccess(
        workspaceId = paulWorkspace.id,
        parentNodeId = paulWorkspace.rootNodeId,
        name = "g"
      )
      paulWorkspaceFromApi = getWorkspace(paulWorkspace.id)

      insideChildren(paulWorkspaceFromApi.rootNode) { children =>
        children.exists(_.name == "g") should be(true)
      }
    }
  }

  test("processing rollups count files and tasks separately at every level") {
    asUser("paul") { implicit controllers =>
      // The fixture's files are all fully processed, so attach outstanding extractor tasks directly:
      // two tasks on one nested file (f/g/1.txt) and one task on a file directly inside f.
      attachOutstandingTasks(itemIds.`f/g/1.txt`.nodeId, count = 2)
      attachOutstandingTasks(itemIds.`f/1.txt`.nodeId, count = 1)

      insideNode(getWorkspace(paulWorkspace.id).rootNode) { root =>
        // two files are processing, with three tasks between them
        processingCounts(root) should be((2L, 3L))

        insideNode(root.children.find(_.id == itemIds.f).value) { f =>
          processingCounts(f) should be((2L, 3L))

          insideNode(f.children.find(_.id == itemIds.`f/g`).value) { g =>
            processingCounts(g) should be((1L, 2L))
          }
          insideNode(f.children.find(_.id == itemIds.`f/h`).value) { h =>
            processingCounts(h) should be((0L, 0L))
          }
        }
      }
    }
  }

  // (files still processing, outstanding tasks) as rolled up onto a folder
  private def processingCounts(node: TreeNode[WorkspaceEntry]): (Long, Long) = node.data match {
    case folder: WorkspaceNode => (folder.descendantsProcessingLeafCount, folder.descendantsProcessingTaskCount)
    case other => fail(s"expected a folder but got $other")
  }

  private def attachOutstandingTasks(nodeId: String, count: Int): Unit = {
    val session = neo4jTestService.neo4jDriver.session()
    try {
      (1 to count).foreach { _ =>
        session.run(
          """MATCH (n:WorkspaceNode {id: $nodeId})
            |MATCH (r:Resource {uri: n.uri})
            |MERGE (e:Extractor {name: 'itest-extractor'})
            |CREATE (r)<-[:TODO]-(e)""".stripMargin,
          parameters("nodeId", nodeId)
        ).consume()
      }
    } finally session.close()
  }

  test("we're back to the initial state after adding folder g") {
    asUser("paul") { implicit controllers =>
      val paulWorkspaceFromApi = getWorkspace(paulWorkspace.id)
      insideChildren(paulWorkspaceFromApi.rootNode) { children =>
        children.exists(_.name == "g") should be(false)
      }
    }
  }

  test("moving folder f between two of paul's workspaces") {
    asUser("paul") { implicit controllers =>
      searchExact("f-1.txt", paulWorkspace.id).hits should be(1)

      val paulWorkspaceTwo = createWorkspace("paul-workspace-2", isPublic = false)
      searchExact("f-1.txt", paulWorkspaceTwo.id).hits should be(0)

      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.f,
        // if no new parent id, it assumes root node
        newWorkspaceId = Some(paulWorkspaceTwo.id)
      )

      insideNode(getWorkspace(paulWorkspaceTwo.id).rootNode) { node =>
        node.name should be("paul-workspace-2")
        node.children.length should be(1)
        val f = node.children.find(_.name == "f").value
        assertUnchangedFolderF(f)
      }
      searchExact("f-1.txt", paulWorkspaceTwo.id).hits should be(1)

      insideNode(getWorkspace(paulWorkspace.id).rootNode) { node =>
        node.name should be("paul-workspace")
        node.children.exists(_.name == "root-1.txt") should be(true)
        node.children.exists(_.name == "f") should be(false)
        node.children.length should be(1)
      }
      searchExact("f-1.txt", paulWorkspace.id).hits should be(0)

      val newFolderInPaulWorkspaceRoot = createWorkspaceFolderAssertingSuccess(
        workspaceId = paulWorkspace.id,
        parentNodeId = paulWorkspace.rootNodeId,
        name = "new"
      )

      // move back, to non-root
      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspaceTwo.id,
        itemId = itemIds.f,
        newParentId = Some(newFolderInPaulWorkspaceRoot),
        newWorkspaceId = Some(paulWorkspace.id)
      )

      insideNode(getWorkspace(paulWorkspace.id).rootNode) { node =>
        node.name should be("paul-workspace")
        node.children.length should be(2)

        insideChildren(node.children.find(_.name == "new").value) { children =>
          assertUnchangedFolderF(children.find(_.name == "f").value)
        }
      }
      searchExact("f-1.txt", paulWorkspace.id).hits should be(1)

      insideNode(getWorkspace(paulWorkspaceTwo.id).rootNode) { node =>
        node.name should be("paul-workspace-2")
        node.id should be(paulWorkspaceTwo.rootNodeId)
        node.children.length should be(0)
      }
      searchExact("f-1.txt", paulWorkspaceTwo.id).hits should be(0)
    }
  }

  test("moving between paul's workspace and jimmy's workspaces") {
    val jimmyWorkspace = asUser("jimmy") { implicit controller =>
      val workspace = createWorkspace("jimmy", isPublic = true)
      searchExact("f-g-1.txt", workspace.id).hits should be(0)
      workspace
    }

    asUser("paul") { implicit controllers =>
      searchExact("f-g-1.txt", paulWorkspace.id).hits should be(1)

      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.f,
        newWorkspaceId = Some(jimmyWorkspace.id)
      )
      searchExact("f-g-1.txt", paulWorkspace.id).hits should be(0)

      insideNode(getWorkspace(jimmyWorkspace.id).rootNode) { node =>
        node.id should be(jimmyWorkspace.rootNodeId)
        node.children.length should be(1)
        val f = node.children.find(_.name == "f").value
        assertUnchangedFolderF(f)
      }
      searchExact("f-g-1.txt", jimmyWorkspace.id).hits should be(1)
    }

    asUser("jimmy") { implicit controller =>
      status(setWorkspaceIsPublic(jimmyWorkspace.id, isPublic = false)) should be(204)
      getWorkspace(jimmyWorkspace.id).isPublic should be(false)
    }

    asUser("paul") { implicit controllers =>
      // Jimmy's workspace is no longer public so Paul cannot move into it
      status(moveWorkspaceItem(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`1.txt`.nodeId,
        newWorkspaceId = Some(jimmyWorkspace.id)
      )) should be(404)

      // or search in it.
      searchExact("f-g-1.txt", jimmyWorkspace.id).hits should be(0)
    }

    asUser("jimmy") { implicit controller =>
      status(setWorkspaceFollowers(jimmyWorkspace.id, List("paul"))) should be(204)
    }

    asUser("paul") { implicit controllers =>
      // Paul is now following Jimmy's workspace so he should be able to search in it
      searchExact("f-g-1.txt", jimmyWorkspace.id).hits should be(1)

      // And move into it
      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`1.txt`.nodeId,
        newWorkspaceId = Some(jimmyWorkspace.id)
      )

      insideNode(getWorkspace(jimmyWorkspace.id).rootNode) { node =>
        node.children.length should be(2)
        node.children.find(_.name == "root-1.txt") shouldBe defined
      }
      searchExact("root-1.txt", jimmyWorkspace.id).hits should be(1)

      // and move back from it into his workspace
      moveWorkspaceItemAssertingSuccess(
        workspaceId = jimmyWorkspace.id,
        itemId = itemIds.`1.txt`.nodeId,
        newWorkspaceId = Some(paulWorkspace.id)
      )

      insideNode(getWorkspace(paulWorkspace.id).rootNode) { node =>
        node.children.find(_.name == "root-1.txt") shouldBe defined
      }
      searchExact("root-1.txt", paulWorkspace.id).hits should be(1)
    }

    asUser("jimmy") { implicit controller =>
      status(setWorkspaceFollowers(jimmyWorkspace.id, List())) should be(204)
    }

    asUser("paul") { implicit controllers =>
      // Jimmy's workspace is no longer shared with Paul so he cannot move into it
      status(moveWorkspaceItem(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`1.txt`.nodeId,
        newWorkspaceId = Some(jimmyWorkspace.id)
      )) should be(404)

      // or search in it
      searchExact("root-1.txt", jimmyWorkspace.id).hits should be(0)

      // Paul also cannot move things out of Jimmy's workspace
      status(moveWorkspaceItem(
        workspaceId = jimmyWorkspace.id,
        itemId = itemIds.f,
        newWorkspaceId = Some(paulWorkspace.id)
      )) should be(404)
    }
  }


  test("moving things within the same workspace") {
    asUser("paul") { implicit controllers =>
      // move file into sibling folder: moving f/g/2.txt into f/h
      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`f/g/2.txt`.nodeId,
        // if no newWorkspaceId, it assumes same workspace
        newParentId = Some(itemIds.`f/h`)
      )
      insideChildren(getWorkspace(paulWorkspace.id).rootNode) { children =>
        insideChildren(children.find(_.name == "f").value) { children =>
          insideChildren(children.find(_.name == "f/h").value) { children =>
            children.length should be(2)
            val `f/g/2.txt` = children.find(_.id == itemIds.`f/g/2.txt`.nodeId).value
            `f/g/2.txt`.data.maybeParentId should contain(itemIds.`f/h`)
          }
          insideChildren(children.find(_.name == "f/g").value) { children =>
            children.length should be(1)
            children.exists(_.id == itemIds.`f/g/2.txt`.nodeId) should be(false)
          }
        }
      }

      // move file into ancestor: moving f/g/1.txt into f
      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`f/g/1.txt`.nodeId,
        newParentId = Some(itemIds.`f`),
      )
      insideChildren(getWorkspace(paulWorkspace.id).rootNode) { children =>
        insideChildren(children.find(_.name == "f").value) { children =>
          children.exists(_.id == itemIds.`f/g/1.txt`.nodeId) should be(true)
          insideChildren(children.find(_.name == "f/g").value) { children =>
            children.length should be(0)
          }
        }
      }

      // move folder into ancestor: moving f/g into root of workspace
      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`f/g`,
        newParentId = Some(paulWorkspace.rootNodeId),
      )
      insideChildren(getWorkspace(paulWorkspace.id).rootNode) { children =>
        children.exists(_.id == itemIds.`f/g`) should be(true)
        insideChildren(children.find(_.name == "f").value) { children =>
          children.exists(_.id == itemIds.`f/g`) should be(false)
        }
      }

      // move file into root: moving files remaining in f into root of workspace
      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`f/1.txt`.nodeId,
        newParentId = Some(paulWorkspace.rootNodeId),
      )
      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`f/2.txt`.nodeId,
        newParentId = Some(paulWorkspace.rootNodeId),
      )
      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        // this one we moved out of g above
        itemId = itemIds.`f/g/1.txt`.nodeId,
        newParentId = Some(paulWorkspace.rootNodeId),
      )
      insideChildren(getWorkspace(paulWorkspace.id).rootNode) { children =>
        children.map(_.name) should contain theSameElementsAs (List(
          "root-1.txt",
          "f-1.txt",
          "f-2.txt",
          "f-g-1.txt",
          "f/g",
          "f"
        ))
        insideChildren(children.find(_.id == itemIds.`f`).value) { children =>
          children.map(_.name) should contain theSameElementsAs List("f/h")
        }
      }
    }
  }

  // Grouped together for efficiency, because these require no reset between them
  test("moving things that should be no-ops") {
    asUser("paul") { implicit controllers =>
      // f/g/1.txt to its current location
      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`f/g/1.txt`.nodeId,
        newParentId = Some(itemIds.`f/g`),
      )
      assertUnchangedPaulWorkspace(getWorkspace(paulWorkspace.id))

      // 1.txt to its current location
      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`1.txt`.nodeId,
        newParentId = Some(paulWorkspace.rootNodeId),
      )
      assertUnchangedPaulWorkspace(getWorkspace(paulWorkspace.id))

      // f/g to its current location
      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`f/g`,
        newParentId = Some(itemIds.`f`),
      )
      assertUnchangedPaulWorkspace(getWorkspace(paulWorkspace.id))

      // f into f/g (an item into its descendant)
      status(moveWorkspaceItem(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`f`,
        newParentId = Some(itemIds.`f/g`),
      )) should be(404)
      assertUnchangedPaulWorkspace(getWorkspace(paulWorkspace.id))

      // root node into f (an item into its descendant)
      status(moveWorkspaceItem(
        workspaceId = paulWorkspace.id,
        itemId = paulWorkspace.rootNodeId,
        newParentId = Some(itemIds.f),
      )) should be(404)
      assertUnchangedPaulWorkspace(getWorkspace(paulWorkspace.id))
    }

    // moving folder f from paul's workspace to jimmy's workspace
    val jimmyWorkspace = asUser("jimmy") { implicit controllers =>
      createWorkspace("jimmy-workspace", isPublic = false)
    }
    asUser("paul") { implicit controllers =>
      status(moveWorkspaceItem(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.`f`,
        newWorkspaceId = Some(jimmyWorkspace.id)
      )) should be(404)
      assertUnchangedPaulWorkspace(getWorkspace(paulWorkspace.id))
    }
    asUser("jimmy") { implicit controllers =>
      inside(getWorkspace(jimmyWorkspace.id).rootNode) {
        case TreeNode(id, name, data, children) => children.length should be(0)
      }
    }

    // moving a workspace root node between workspace
    asUser("paul") { implicit controllers =>
      val paulWorkspaceTwo = createWorkspace("paul-workspace-2", isPublic = false)
      status(moveWorkspaceItem(
        workspaceId = paulWorkspace.id,
        itemId = paulWorkspace.rootNodeId,
        newWorkspaceId = Some(paulWorkspaceTwo.id)
      )) should be(404)
      assertUnchangedPaulWorkspace(getWorkspace(paulWorkspace.id))
    }

    // moving without supplying either a new parent or a new workspace
    asUser("paul") { implicit controllers =>
      // this one is 400 (Bad Request) rather than 404 because we're not hiding any
      // sensitive information about workspace existence, it's simply that the
      // endpoint has been called incorrectly
      status(moveWorkspaceItem(
        workspaceId = paulWorkspace.id,
        itemId = paulWorkspace.rootNodeId,
      )) should be(400)
      assertUnchangedPaulWorkspace(getWorkspace(paulWorkspace.id))
    }
  }

  test("Paul can rename his workspace") {
    asUser("paul") { implicit controllers =>

      status(setWorkspaceName(
        workspaceId = paulWorkspace.id,
        name = "paul-workspace-renamed"
      )) should be(204)

      val paulWorkspaceFromApi = getWorkspace(paulWorkspace.id)
      insideNode(paulWorkspaceFromApi.rootNode) { node =>
        node.name should be("paul-workspace-renamed")
      }
      paulWorkspaceFromApi.name should be("paul-workspace-renamed")
    }
  }

  test("Creating a folder inside different kinds of workspace") {
    asUser("paul") { implicit controllers =>
      val insidePrivate = createWorkspaceFolderAssertingSuccess(
        workspaceId = paulWorkspace.id,
        parentNodeId = paulWorkspace.rootNodeId,
        name = "insidePrivate"
      )

      status(setWorkspaceIsPublic(
        workspaceId = paulWorkspace.id,
        isPublic = true
      )) should be(204)

      val insidePublic = createWorkspaceFolderAssertingSuccess(
        workspaceId = paulWorkspace.id,
        parentNodeId = paulWorkspace.rootNodeId,
        name = "insidePublic"
      )

      status(setWorkspaceFollowers(paulWorkspace.id, List("jimmy"))) should be(204)

      val insidePublicWithFollower = createWorkspaceFolderAssertingSuccess(
        workspaceId = paulWorkspace.id,
        parentNodeId = paulWorkspace.rootNodeId,
        name = "insidePublicWithFollower"
      )

      status(setWorkspaceFollowers(paulWorkspace.id, List("jimmy", "barry"))) should be(204)

      val insidePublicWithFollowers = createWorkspaceFolderAssertingSuccess(
        workspaceId = paulWorkspace.id,
        parentNodeId = paulWorkspace.rootNodeId,
        name = "insidePublicWithFollowers"
      )

      val paulWorkspaceFromApi = getWorkspace(paulWorkspace.id)
      insideChildren(paulWorkspaceFromApi.rootNode) { children =>
        children.map(_.id) should contain allOf(insidePrivate, insidePublic, insidePublicWithFollower, insidePublicWithFollowers)
      }
    }
  }

  test("Permissions when creating folders") {
    val jimmyWorkspace = asUser("jimmy") { implicit controller =>
      createWorkspace("jimmy", isPublic = true)
    }

    asUser("paul") { implicit controllers =>
      createWorkspaceFolderAssertingSuccess(
        workspaceId = jimmyWorkspace.id,
        parentNodeId = jimmyWorkspace.rootNodeId,
        name = "f"
      )
    }

    asUser("jimmy") { implicit controller =>
      status(setWorkspaceIsPublic(jimmyWorkspace.id, isPublic = false)) should be(204)
      getWorkspace(jimmyWorkspace.id).isPublic should be(false)
    }

    asUser("paul") { implicit controllers =>
      // Jimmy's workspace is no longer public so Paul cannot create a folder in it
      status(createWorkspaceFolder(
        workspaceId = jimmyWorkspace.id,
        parentNodeId = jimmyWorkspace.rootNodeId,
        name = "g"
      )) should be(404)
    }

    asUser("jimmy") { implicit controller =>
      status(setWorkspaceFollowers(jimmyWorkspace.id, List("paul"))) should be(204)
    }

    asUser("paul") { implicit controllers =>
      // Paul is now following Jimmy's workspace so he should be able to create a folder in it
      createWorkspaceFolderAssertingSuccess(
        workspaceId = jimmyWorkspace.id,
        parentNodeId = jimmyWorkspace.rootNodeId,
        name = "h"
      )
    }

    asUser("jimmy") { implicit controller =>
      status(setWorkspaceFollowers(jimmyWorkspace.id, List())) should be(204)
    }

    asUser("paul") { implicit controllers =>
      // Jimmy's workspace is no longer shared with Paul so he cannot create a folder in it
      status(createWorkspaceFolder(
        workspaceId = jimmyWorkspace.id,
        parentNodeId = jimmyWorkspace.rootNodeId,
        name = "i"
      )) should be(404)
    }
  }

  test("workspace metadata includes nodeCount") {
    asUser("paul") { implicit controllers =>
      val allMetadata = getAllWorkspaces()
      val paulMetadata = allMetadata.find(_.id == paulWorkspace.id).value

      // buildTree creates 9 items (6 files + 3 folders) plus the root node = 10
      paulMetadata.nodeCount should contain(10L)
    }
  }

  test("nodeCount updates when items are added") {
    asUser("paul") { implicit controllers =>
      createWorkspaceFolderAssertingSuccess(
        workspaceId = paulWorkspace.id,
        parentNodeId = paulWorkspace.rootNodeId,
        name = "new-folder"
      )

      val allMetadata = getAllWorkspaces()
      val paulMetadata = allMetadata.find(_.id == paulWorkspace.id).value

      paulMetadata.nodeCount should contain(11L)
    }
  }

  test("single-workspace metadata returns nodeCount without the tree") {
    asUser("paul") { implicit controllers =>
      val metadata = getWorkspaceMetadata(paulWorkspace.id)

      metadata.id should be(paulWorkspace.id)
      metadata.name should be(paulWorkspace.name)
      // the same count the workspace list reports: 9 items plus the root node
      metadata.nodeCount should contain(10L)
    }
  }

  test("single-workspace metadata respects workspace access") {
    asUser("barry") { implicit controllers =>
      status(controllers.workspace.getMetadata(paulWorkspace.id).apply(FakeRequest())) should be(404)
    }
    asUser("paul") { implicit controllers =>
      status(controllers.workspace.getMetadata("does-not-exist").apply(FakeRequest())) should be(404)
    }
  }

  // === Lazy-loading read primitives (issue #744) ===
  // These verify the new endpoints against the same paulWorkspace fixture the eager tests use, so
  // the lazy path is checked for parity with the eager full-tree path.

  test("rootChildren returns the root node and its direct children only") {
    asUser("paul") { implicit controllers =>
      val eagerTopLevel = getWorkspace(paulWorkspace.id).rootNode match {
        case TreeNode(_, _, _, children) => children
        case other => fail(s"expected the workspace root to be a TreeNode, got $other")
      }

      insideNode(getWorkspaceRootChildren(paulWorkspace.id)) { root =>
        root.id should be(paulWorkspace.rootNodeId)
        root.name should be("paul-workspace")

        // same direct children as the eager tree's top level
        root.children.map(_.name) should contain theSameElementsAs eagerTopLevel.map(_.name)
        root.children.map(_.name) should contain theSameElementsAs List("root-1.txt", "f")

        // a file child is a leaf...
        root.children.find(_.name == "root-1.txt").value shouldBe a[TreeLeaf[_]]
        // ...and a folder child is a lazy TreeNode with no children loaded yet
        insideNode(root.children.find(_.name == "f").value) { f =>
          f.id should be(itemIds.f)
          f.children should be(empty)
        }
      }
    }
  }

  test("node children returns a folder's direct children with subfolders lazy") {
    asUser("paul") { implicit controllers =>
      insideNode(getWorkspaceNodeChildren(paulWorkspace.id, itemIds.f)) { f =>
        f.id should be(itemIds.f)
        f.name should be("f")
        f.data.maybeParentId should contain(paulWorkspace.rootNodeId)

        f.children.map(_.name) should contain theSameElementsAs List("f-1.txt", "f-2.txt", "f/g", "f/h")
        f.children.find(_.name == "f-1.txt").value shouldBe a[TreeLeaf[_]]

        // subfolders come back as lazy placeholders, not expanded
        insideChildren(f.children.find(_.name == "f/g").value)(_ should be(empty))
        insideChildren(f.children.find(_.name == "f/h").value)(_ should be(empty))
      }
    }
  }

  test("node children for a leaf folder returns it with no children") {
    asUser("paul") { implicit controllers =>
      insideNode(getWorkspaceNodeChildren(paulWorkspace.id, itemIds.`f/h`)) { fh =>
        fh.children.map(_.name) should contain theSameElementsAs List("f-h-1.txt")
      }
    }
  }

  test("requesting children of a node that does not exist is a 404") {
    asUser("paul") { implicit controllers =>
      status(controllers.workspace.getNodeChildren(paulWorkspace.id, "does-not-exist").apply(FakeRequest())) should be(404)
    }
  }

  test("ancestors returns the root-first path, each populated with its children") {
    asUser("paul") { implicit controllers =>
      val ancestors = getWorkspaceAncestors(paulWorkspace.id, itemIds.`f/g/1.txt`.nodeId)

      // root -> f -> f/g (the target itself is excluded)
      ancestors.map(_.id) should be(List(paulWorkspace.rootNodeId, itemIds.f, itemIds.`f/g`))

      insideChildren(ancestors.head)(_.map(_.name) should contain theSameElementsAs List("root-1.txt", "f"))
      insideChildren(ancestors(1))(_.map(_.name) should contain theSameElementsAs List("f-1.txt", "f-2.txt", "f/g", "f/h"))
      insideChildren(ancestors(2)) { children =>
        children.map(_.name) should contain theSameElementsAs List("f-g-1.txt", "f-g-2.txt")
        // the deep-linked target is materialised as a child of the last ancestor
        children.exists(_.id == itemIds.`f/g/1.txt`.nodeId) should be(true)
      }
    }
  }

  test("ancestors of a direct child of root is just the root") {
    asUser("paul") { implicit controllers =>
      getWorkspaceAncestors(paulWorkspace.id, itemIds.f).map(_.id) should be(List(paulWorkspace.rootNodeId))
    }
  }

  test("ancestors of the root itself is empty") {
    asUser("paul") { implicit controllers =>
      getWorkspaceAncestors(paulWorkspace.id, paulWorkspace.rootNodeId) should be(empty)
    }
  }

  test("ancestors of a node that does not exist is a 404") {
    asUser("paul") { implicit controllers =>
      status(controllers.workspace.getNodeAncestors(paulWorkspace.id, "does-not-exist").apply(FakeRequest())) should be(404)
    }
  }

  test("aggregate counts match the eager tree's root rollup") {
    asUser("paul") { implicit controllers =>
      val aggregate = getWorkspaceAggregate(paulWorkspace.id)

      // deterministic structure of the fixture: 6 files, 3 folders (excluding the root)
      aggregate.fileCount should be(6)
      aggregate.folderCount should be(3)

      // parity with the rollup the eager full-tree path computes on the root node
      inside(getWorkspace(paulWorkspace.id).rootNode) {
        case TreeNode(_, _, root: WorkspaceNode, _) =>
          aggregate.fileCount should be(root.descendantsLeafCount)
          aggregate.folderCount should be(root.descendantsNodeCount)
          aggregate.processingTaskCount should be(root.descendantsProcessingTaskCount)
          aggregate.processingFileCount should be(root.descendantsProcessingLeafCount)
          aggregate.failedCount should be(root.descendantsFailedCount)
      }
    }
  }

  test("aggregate counts outstanding tasks and failed extractions, excluding failed files from the task count") {
    asUser("paul") { implicit controllers =>
      // The fixture uploads files that ingest cleanly, so inject the status the pipeline never
      // leaves behind: outstanding extractor tasks on two files, and a failed extraction on a third.
      addOutstandingTasks(itemIds.`f/1.txt`.nodeId, count = 2)
      addOutstandingTasks(itemIds.`f/2.txt`.nodeId, count = 1)
      // A failed file that *also* has an outstanding task: it must count as 1 failure and contribute
      // 0 to the task count — exercising the `AND NOT hasFailures` guard in the aggregate's sum(CASE).
      addFailedExtraction(itemIds.`f/g/1.txt`.nodeId)
      addOutstandingTasks(itemIds.`f/g/1.txt`.nodeId, count = 1)

      val aggregate = getWorkspaceAggregate(paulWorkspace.id)

      aggregate.failedCount should be(1)
      // 2 (f-1.txt) + 1 (f-2.txt); f-g-1.txt's task is excluded because its extraction failed
      aggregate.processingTaskCount should be(3)
      // f-1.txt and f-2.txt are processing; f-g-1.txt counts as failed, not as processing.
      aggregate.processingFileCount should be(2)

      // the two independent implementations now agree on non-zero data (a real cross-check)
      inside(getWorkspace(paulWorkspace.id).rootNode) {
        case TreeNode(_, _, root: WorkspaceNode, _) =>
          aggregate.processingTaskCount should be(root.descendantsProcessingTaskCount)
          aggregate.processingFileCount should be(root.descendantsProcessingLeafCount)
          aggregate.failedCount should be(root.descendantsFailedCount)
      }
    }
  }

  // Attach `count` outstanding extractor tasks to a workspace file's blob. The fixture's files are
  // all fully processed, so this is how we exercise a non-zero processing-task count.
  private def addOutstandingTasks(nodeId: String, count: Int): Unit =
    (1 to count).foreach(_ =>
      runOnNeo4j(
        """MATCH (n:WorkspaceNode {id: $nodeId})
          |MATCH (r:Resource {uri: n.uri})
          |MERGE (e:Extractor {name: 'itest-extractor'})
          |CREATE (r)<-[:TODO]-(e)""".stripMargin,
        nodeId,
      ),
    )

  // Attach a failed extraction to a workspace file's blob.
  private def addFailedExtraction(nodeId: String): Unit =
    runOnNeo4j(
      """MATCH (n:WorkspaceNode {id: $nodeId})
        |MATCH (r:Resource {uri: n.uri})
        |MERGE (e:Extractor {name: 'itest-extractor'})
        |CREATE (r)<-[:EXTRACTION_FAILURE]-(e)""".stripMargin,
      nodeId,
    )

  private def runOnNeo4j(query: String, nodeId: String): Unit = {
    val session = neo4jTestService.neo4jDriver.session()
    try session.run(query, parameters("nodeId", nodeId)).consume()
    finally session.close()
  }

  test("lazy read endpoints respect workspace access") {
    // barry neither owns nor follows paul's private workspace, so every lazy read 404s for him
    asUser("barry") { implicit controllers =>
      status(controllers.workspace.getRootChildren(paulWorkspace.id).apply(FakeRequest())) should be(404)
      status(controllers.workspace.getNodeChildren(paulWorkspace.id, itemIds.f).apply(FakeRequest())) should be(404)
      status(controllers.workspace.getNodeAncestors(paulWorkspace.id, itemIds.f).apply(FakeRequest())) should be(404)
      status(controllers.workspace.getAggregate(paulWorkspace.id).apply(FakeRequest())) should be(404)
    }
  }

  test("node children carry inline processing status on file children") {
    // Inline status on the children fetch is the contract the lazy frontend (#744 Stages 4–5)
    // depends on instead of a separate per-folder status round-trip. The fixture's files all
    // ingest cleanly, so inject the states the pipeline never leaves behind.
    addOutstandingTasks(itemIds.`f/1.txt`.nodeId, count = 2)
    addOutstandingTasks(itemIds.`f/2.txt`.nodeId, count = 1)
    addFailedExtraction(itemIds.`f/g/1.txt`.nodeId)

    asUser("paul") { implicit controllers =>
      insideNode(getWorkspaceNodeChildren(paulWorkspace.id, itemIds.f)) { f =>
        inside(f.children.find(_.name == "f-1.txt").value) {
          case TreeLeaf(_, _, leaf: WorkspaceLeaf, _) =>
            leaf.processingStage should be(ProcessingStage.Processing(2, None))
        }
        inside(f.children.find(_.name == "f-2.txt").value) {
          case TreeLeaf(_, _, leaf: WorkspaceLeaf, _) =>
            leaf.processingStage should be(ProcessingStage.Processing(1, None))
        }
      }

      insideNode(getWorkspaceNodeChildren(paulWorkspace.id, itemIds.`f/g`)) { fg =>
        inside(fg.children.find(_.name == "f-g-1.txt").value) {
          case TreeLeaf(_, _, leaf: WorkspaceLeaf, _) =>
            leaf.processingStage should be(ProcessingStage.Failed)
        }
        inside(fg.children.find(_.name == "f-g-2.txt").value) {
          case TreeLeaf(_, _, leaf: WorkspaceLeaf, _) =>
            leaf.processingStage should be(ProcessingStage.Processed)
        }
      }
    }
  }

  test("children and parent carry capturedFromURL when the node came from a remote ingest") {
    // Wire folder f to a RemoteIngest node, as the capture pipeline does for captured items.
    runOnNeo4j(
      """MATCH (n:WorkspaceNode {id: $nodeId})
        |CREATE (n)-[:FROM]->(:RemoteIngest {url: 'https://example.org/captured'})""".stripMargin,
      itemIds.f,
    )

    asUser("paul") { implicit controllers =>
      // ...as a child of the root, matching what the eager query has always returned...
      insideNode(getWorkspaceRootChildren(paulWorkspace.id)) { root =>
        inside(root.children.find(_.id == itemIds.f).value) {
          case TreeNode(_, _, node: WorkspaceNode, _) =>
            node.maybeCapturedFromURL should contain("https://example.org/captured")
        }
      }
      // ...and as the parent of a children fetch, which the client merge adopts wholesale —
      // without this the URL would be wiped whenever the folder is refreshed (#744 Stage 4).
      insideNode(getWorkspaceNodeChildren(paulWorkspace.id, itemIds.f)) { f =>
        inside(f.data) {
          case node: WorkspaceNode =>
            node.maybeCapturedFromURL should contain("https://example.org/captured")
        }
      }
    }
  }

  test("requesting children of a file node is a 404, not a folder-shaped response") {
    asUser("paul") { implicit controllers =>
      status(controllers.workspace.getNodeChildren(paulWorkspace.id, itemIds.`f/1.txt`.nodeId).apply(FakeRequest())) should be(404)
    }
  }

  test("lazy read endpoints work on a public workspace the user neither owns nor follows") {
    val publicWorkspace = asUser("paul") { implicit controllers =>
      createWorkspace("paul-public-workspace", isPublic = true)
    }

    asUser("barry") { implicit controllers =>
      // an empty workspace's root loads with no children (the null-child OPTIONAL MATCH path)
      insideNode(getWorkspaceRootChildren(publicWorkspace.id)) { root =>
        root.id should be(publicWorkspace.rootNodeId)
        root.children should be(empty)
      }

      getWorkspaceAncestors(publicWorkspace.id, publicWorkspace.rootNodeId) should be(empty)

      val aggregate = getWorkspaceAggregate(publicWorkspace.id)
      aggregate.fileCount should be(0)
      aggregate.folderCount should be(0)
    }
  }

  test("lazy reads of a node that belongs to a different workspace are a 404") {
    // itemIds.f exists, but in paul's first workspace — the PART_OF match must reject a probe
    // that pairs it with a workspace the node is not part of.
    val otherWorkspace = asUser("paul") { implicit controllers =>
      createWorkspace("paul-other-workspace", isPublic = false)
    }

    asUser("paul") { implicit controllers =>
      status(controllers.workspace.getNodeChildren(otherWorkspace.id, itemIds.f).apply(FakeRequest())) should be(404)
      status(controllers.workspace.getNodeAncestors(otherWorkspace.id, itemIds.f).apply(FakeRequest())) should be(404)
    }
  }

  // === Root marker (issue #744, Stage 3.5) ===
  // A workspace stores its root folder's id as rootNodeId, so finding the root is an index seek and
  // not a scan of every node. Every test above already runs on marked workspaces, because the
  // fixtures are created through the API. The ones below cover the marker itself, and workspaces
  // created before it existed.

  // Stand in for a workspace created before the marker existed and not yet backfilled.
  private def removeRootNodeIdMarker(workspaceId: String): Unit = {
    val session = neo4jTestService.neo4jDriver.session()
    try session.run("MATCH (w:Workspace {id: $workspaceId}) REMOVE w.rootNodeId", parameters("workspaceId", workspaceId)).consume()
    finally session.close()
  }

  test("workspace metadata carries the root node id, on the single endpoint and in the list") {
    asUser("paul") { implicit controllers =>
      // paulWorkspace.rootNodeId is read from the eager tree, so this is an independent check
      getWorkspaceMetadata(paulWorkspace.id).rootNodeId should contain(paulWorkspace.rootNodeId)
      getAllWorkspaces().find(_.id == paulWorkspace.id).value.rootNodeId should contain(paulWorkspace.rootNodeId)
    }
  }

  test("metadata omits the root node id for a workspace with no marker") {
    removeRootNodeIdMarker(paulWorkspace.id)

    asUser("paul") { implicit controllers =>
      getWorkspaceMetadata(paulWorkspace.id).rootNodeId should be(empty)
      getAllWorkspaces().find(_.id == paulWorkspace.id).value.rootNodeId should be(empty)
    }
  }

  test("rootChildren falls back to finding the root of a workspace with no marker") {
    removeRootNodeIdMarker(paulWorkspace.id)

    asUser("paul") { implicit controllers =>
      insideNode(getWorkspaceRootChildren(paulWorkspace.id)) { root =>
        root.id should be(paulWorkspace.rootNodeId)
        root.children.map(_.name) should contain theSameElementsAs List("root-1.txt", "f")
      }
    }
    // the fallback makes the same access check: barry can't see paul's private workspace
    asUser("barry") { implicit controllers =>
      status(controllers.workspace.getRootChildren(paulWorkspace.id).apply(FakeRequest())) should be(404)
    }
  }

  test("a workspace with no marker can still be renamed") {
    removeRootNodeIdMarker(paulWorkspace.id)

    asUser("paul") { implicit controllers =>
      status(setWorkspaceName(paulWorkspace.id, "paul-workspace-renamed")) should be(204)

      val renamed = getWorkspace(paulWorkspace.id)
      renamed.name should be("paul-workspace-renamed")
      insideNode(renamed.rootNode) { root =>
        root.name should be("paul-workspace-renamed")
      }
    }
  }

  test("an item can still be moved to the root of a workspace with no marker") {
    asUser("paul") { implicit controllers =>
      val unmarkedWorkspace = createWorkspace("paul-unmarked-workspace", isPublic = false)
      removeRootNodeIdMarker(unmarkedWorkspace.id)

      moveWorkspaceItemAssertingSuccess(
        workspaceId = paulWorkspace.id,
        itemId = itemIds.f,
        // no new parent id, so the destination is the other workspace's root
        newWorkspaceId = Some(unmarkedWorkspace.id)
      )

      insideNode(getWorkspace(unmarkedWorkspace.id).rootNode) { root =>
        root.children.map(_.name) should be(List("f"))
      }
    }
  }

  test("an ambiguous unmarked workspace remains readable but cannot be renamed or used as a root destination") {
    removeRootNodeIdMarker(paulWorkspace.id)
    Using.resource(neo4jTestService.neo4jDriver.session()) { session =>
      session.run(
        "MATCH (w:Workspace {id: $id}) CREATE (w)<-[:PART_OF]-(:WorkspaceNode {type: 'folder'})",
        parameters("id", paulWorkspace.id)
      ).consume()
    }

    asUser("paul") { implicit controllers =>
      getWorkspaceRootChildren(paulWorkspace.id).id should be(paulWorkspace.rootNodeId)
      status(setWorkspaceName(paulWorkspace.id, "wrong-name")) should be(500)
      getWorkspaceMetadata(paulWorkspace.id).name should be(paulWorkspace.name)

      val source = createWorkspace("source", isPublic = false)
      val folder = createWorkspaceFolderAssertingSuccess(source.id, source.rootNodeId, "to-move")
      status(moveWorkspaceItem(source.id, folder, newWorkspaceId = Some(paulWorkspace.id))) should be(500)
      insideNode(getWorkspaceRootChildren(source.id)) { root =>
        root.children.map(_.id) should be(List(folder))
      }
    }
  }

  test("a marker pointing at a child folder cannot redirect a root read or rename") {
    Using.resource(neo4jTestService.neo4jDriver.session()) { session =>
      session.run(
        "MATCH (w:Workspace {id: $id}) SET w.rootNodeId = $child",
        parameters("id", paulWorkspace.id, "child", itemIds.f)
      ).consume()
    }

    asUser("paul") { implicit controllers =>
      status(controllers.workspace.getRootChildren(paulWorkspace.id).apply(FakeRequest())) should be(404)
      status(setWorkspaceName(paulWorkspace.id, "wrong-name")) should be(404)
      assertUnchangedPaulWorkspace(getWorkspace(paulWorkspace.id))
    }
  }

  test("the root audit and backfill agree on malformed workspaces and only mark a sole folder with an id") {
    val scripts = Path.of("..", "scripts", "neo4j")
    val audit = Files.readString(scripts.resolve("audit-workspace-root-node-id.cypher"))
    val backfill = Files.readString(scripts.resolve("backfill-workspace-root-node-id.cypher"))
    removeRootNodeIdMarker(paulWorkspace.id)

    Using.resource(neo4jTestService.neo4jDriver.session()) { session =>
      session.run(
        """CREATE (:Workspace {id: 'file'})<-[:PART_OF]-(:WorkspaceNode {type: 'file', id: 'file-root'}),
          |       (:Workspace {id: 'missing-id'})<-[:PART_OF]-(:WorkspaceNode {type: 'folder'}),
          |       (two:Workspace {id: 'two'})<-[:PART_OF]-(:WorkspaceNode {type: 'folder', id: 'first'}),
          |       (two)<-[:PART_OF]-(:WorkspaceNode {type: 'folder'}),
          |       (stale:Workspace {id: 'stale', rootNodeId: 'child'})<-[:PART_OF]-(root:WorkspaceNode {type: 'folder', id: 'real'}),
          |       (stale)<-[:PART_OF]-(child:WorkspaceNode {type: 'folder', id: 'child'})-[:PARENT]->(root)
          |""".stripMargin
      ).consume()

      val before = session.run(audit).single()
      before.get("unmarkedWithOneRoot").asLong() should be(1L)
      before.get("unmarkedWithInvalidRoot").asLong() should be(2L)
      before.get("unmarkedWithSeveralRoots").asLong() should be(1L)
      before.get("markedButRootInvalid").asLong() should be(1L)

      session.run(backfill).consume().counters().propertiesSet() should be(1)
      session.run(backfill).consume().counters().propertiesSet() should be(0)
      val after = session.run(audit).single()
      after.get("unmarkedWithOneRoot").asLong() should be(0L)
      after.get("marked").asLong() should be(2L)
      after.get("markedButRootInvalid").asLong() should be(1L)
    }
    asUser("paul") { implicit controllers =>
      getWorkspaceMetadata(paulWorkspace.id).rootNodeId should contain(paulWorkspace.rootNodeId)
    }
  }

  // === Bounded children (issue #744, Stage 3.6) ===
  // The lazy reads return at most a configured number of children per folder, and say how many the
  // folder really has and whether the list holds all of them. The controllers above run with the
  // default limit, which the fixture never reaches, so the tests that need a small limit call the
  // annotations service directly.
  //
  // Fixture reminder: f holds two folders (f/g, f/h) and two files (f-1.txt, f-2.txt).

  private lazy val annotations = new Neo4jAnnotations(
    neo4jTestService.neo4jDriver, executionContext, Neo4jQueryLoggingConfig(1.second, logAllQueries = false)
  )

  private def childrenWithLimit(nodeId: String, maxChildren: Int): TreeNode[WorkspaceEntry] =
    annotations.getWorkspaceChildren("paul", paulWorkspace.id, Some(nodeId), maxChildren).await() match {
      case TreeNode(id, name, data, children) => TreeNode(id, name, data, children)
      case other => fail(s"expected a folder, got $other")
    }

  private def childCounts(node: TreeNode[WorkspaceEntry]): (Option[Long], Option[Boolean]) = node.data match {
    case folder: WorkspaceNode => (folder.childCount, folder.childrenComplete)
    case other => fail(s"expected folder data, got $other")
  }

  test("children under the limit are complete and carry the true child count") {
    asUser("paul") { implicit controllers =>
      insideNode(getWorkspaceNodeChildren(paulWorkspace.id, itemIds.f)) { f =>
        f.children should have size 4
        childCounts(f) should be((Some(4L), Some(true)))
      }
      insideNode(getWorkspaceRootChildren(paulWorkspace.id)) { root =>
        childCounts(root) should be((Some(2L), Some(true)))
      }
      // an empty folder is complete, with a count of zero
      val emptyFolder = createWorkspaceFolderAssertingSuccess(paulWorkspace.id, itemIds.`f/h`, "empty")
      insideNode(getWorkspaceNodeChildren(paulWorkspace.id, emptyFolder)) { folder =>
        folder.children should be(empty)
        childCounts(folder) should be((Some(0L), Some(true)))
      }
    }
  }

  test("the eager whole-tree response does not carry the bounded-read fields") {
    asUser("paul") { implicit controllers =>
      insideNode(getWorkspace(paulWorkspace.id).rootNode) { root =>
        childCounts(root) should be((None, None))
      }
    }
  }

  test("children are cut at the limit, folders first then by name, and flagged incomplete") {
    val two = childrenWithLimit(itemIds.f, maxChildren = 2)
    two.children.map(_.name) should be(List("f/g", "f/h"))
    childCounts(two) should be((Some(4L), Some(false)))
    // the cut children are still real entries: subfolders are lazy placeholders
    insideChildren(two.children.head)(_ should be(empty))

    val three = childrenWithLimit(itemIds.f, maxChildren = 3)
    three.children.map(_.name) should be(List("f/g", "f/h", "f-1.txt"))
    childCounts(three) should be((Some(4L), Some(false)))

    // exactly at the limit nothing is cut, so the folder is complete
    val four = childrenWithLimit(itemIds.f, maxChildren = 4)
    four.children.map(_.name) should be(List("f/g", "f/h", "f-1.txt", "f-2.txt"))
    childCounts(four) should be((Some(4L), Some(true)))
  }

  test("children order ignores case and breaks ties on id, so a cut returns the same children every time") {
    val folder = asUser("paul") { implicit controllers =>
      val folder = createWorkspaceFolderAssertingSuccess(paulWorkspace.id, paulWorkspace.rootNodeId, "ordering")
      List("b", "A", "a", "C").foreach(createWorkspaceFolderAssertingSuccess(paulWorkspace.id, folder, _))
      folder
    }

    val all = childrenWithLimit(folder, maxChildren = 10).children
    all.map(_.name.toLowerCase) should be(List("a", "a", "b", "c"))
    // "A" and "a" sort equal by name, so the id decides between them
    all.take(2).map(_.id) should be(all.take(2).map(_.id).sorted)

    (1 to 3).foreach { _ =>
      childrenWithLimit(folder, maxChildren = 3).children.map(_.id) should be(all.take(3).map(_.id))
    }
  }

  test("ancestors are bounded but always include the child on the path to the target") {
    // With a limit of one, each ancestor would normally return only its first child. f-g-2.txt is
    // the second child of f/g, and f/h the second child of f, so both are beyond the limit.
    val toFile = annotations.getWorkspaceAncestors("paul", paulWorkspace.id, itemIds.`f/g/2.txt`.nodeId, maxChildren = 1).await()
    toFile.map(_.id) should be(List(paulWorkspace.rootNodeId, itemIds.f, itemIds.`f/g`))
    insideChildren(toFile(0))(_.map(_.id) should be(List(itemIds.f)))
    insideChildren(toFile(1))(_.map(_.id) should be(List(itemIds.`f/g`)))
    insideChildren(toFile(2))(_.map(_.id) should be(List(itemIds.`f/g/2.txt`.nodeId)))
    insideNode(toFile(1))(childCounts(_) should be((Some(4L), Some(false))))
    insideNode(toFile(2))(childCounts(_) should be((Some(2L), Some(false))))

    val toFolder = annotations.getWorkspaceAncestors("paul", paulWorkspace.id, itemIds.`f/h/1.txt`.nodeId, maxChildren = 1).await()
    insideChildren(toFolder(1))(_.map(_.id) should be(List(itemIds.`f/h`)))

    // with room for more, the on-path child comes with the first of the others, not instead of them
    val roomy = annotations.getWorkspaceAncestors("paul", paulWorkspace.id, itemIds.`f/g/2.txt`.nodeId, maxChildren = 3).await()
    insideChildren(roomy(1))(_.map(_.name) should contain theSameElementsAs List("f/g", "f/h", "f-1.txt"))
    insideNode(roomy(2))(childCounts(_) should be((Some(2L), Some(true))))
  }

  test("ancestors under the default limit are complete") {
    asUser("paul") { implicit controllers =>
      getWorkspaceAncestors(paulWorkspace.id, itemIds.`f/g/1.txt`.nodeId).foreach { ancestor =>
        insideNode(ancestor)(childCounts(_)._2 should contain(true))
      }
    }
  }

  // === In-progress captures in the lazy reads (issue #744, Stage 4a) ===
  // While a Capture from URL job runs, the whole-tree load shows a placeholder leaf for each
  // unfinished task, in a folder named after the capture. The lazy reads must put the same
  // placeholders in the same places, or refreshing one folder would lose them.

  private lazy val remoteIngestStore = new Neo4jRemoteIngestStore(
    neo4jTestService.neo4jDriver, executionContext, Neo4jQueryLoggingConfig(1.second, logAllQueries = false)
  )

  // Start a capture into a folder of paul's workspace, as the capture endpoint does before it
  // hands the job to the remote worker. Returns the id of the placeholder folder.
  private def startCapture(parentFolderId: String, title: String): String = {
    val id = remoteIngestStore.insertRemoteIngest(
      id = UUID.randomUUID().toString,
      title = title,
      workspaceId = paulWorkspace.id,
      parentFolderId = parentFolderId,
      collection = "e2e-test-paul",
      createdAt = DateTime.now,
      url = "https://example.org/captured",
      username = "paul",
      mediaDownloadId = UUID.randomUUID().toString,
      webpageSnapshotId = UUID.randomUUID().toString,
      language = "english"
    ).await()
    s"RemoteIngest/$id"
  }

  private def eagerNode(nodeId: String)(implicit controllers: Controllers): TreeNode[WorkspaceEntry] =
    TreeEntry.findNodeById(getWorkspace(paulWorkspace.id).rootNode, nodeId).value match {
      case TreeNode(id, name, data, children) => TreeNode(id, name, data, children)
      case other => fail(s"expected a folder, got $other")
    }

  test("a capture with no folder yet appears in its parent as a complete placeholder folder") {
    val placeholderId = startCapture(itemIds.f, "Captured page")

    asUser("paul") { implicit controllers =>
      val eagerPlaceholder = eagerNode(placeholderId)
      eagerPlaceholder.children should have size 2

      insideNode(getWorkspaceNodeChildren(paulWorkspace.id, itemIds.f)) { f =>
        // the same children as the whole-tree load shows in f
        f.children.map(_.id) should contain theSameElementsAs eagerNode(itemIds.f).children.map(_.id)
        childCounts(f) should be((Some(5L), Some(true)))

        insideNode(f.children.find(_.id == placeholderId).value) { placeholder =>
          placeholder.name should be("Captured page")
          // it is not in the database, so its task leaves come with it and it says it is complete
          placeholder.children.map(_.id) should contain theSameElementsAs eagerPlaceholder.children.map(_.id)
          childCounts(placeholder) should be((Some(2L), Some(true)))
          all(placeholder.children.map(_.data.maybeParentId)) should contain(placeholderId)
        }
      }
      // nothing is added to folders the capture does not touch
      insideNode(getWorkspaceNodeChildren(paulWorkspace.id, itemIds.`f/g`)) { fg =>
        fg.children.map(_.name) should contain theSameElementsAs List("f-g-1.txt", "f-g-2.txt")
      }
    }
  }

  test("a capture into the root appears in rootChildren and on the ancestors path") {
    val placeholderId = startCapture(paulWorkspace.rootNodeId, "Captured page")

    asUser("paul") { implicit controllers =>
      insideNode(getWorkspaceRootChildren(paulWorkspace.id)) { root =>
        root.children.map(_.id) should contain theSameElementsAs List(itemIds.`1.txt`.nodeId, itemIds.f, placeholderId)
      }
      val ancestors = getWorkspaceAncestors(paulWorkspace.id, itemIds.`f/1.txt`.nodeId)
      insideChildren(ancestors.head)(_.map(_.id) should contain(placeholderId))
    }
  }

  test("once the capture's folder exists the task placeholders are read inside it, matched ignoring case") {
    val (placeholderId, captureFolder) = asUser("paul") { implicit controllers =>
      val captureFolder = createWorkspaceFolderAssertingSuccess(paulWorkspace.id, itemIds.f, "captured PAGE")
      (startCapture(itemIds.f, "Captured page"), captureFolder)
    }

    asUser("paul") { implicit controllers =>
      val eagerTaskIds = eagerNode(captureFolder).children.map(_.id)
      eagerTaskIds should have size 2

      // no stand-in folder next to the real one
      insideNode(getWorkspaceNodeChildren(paulWorkspace.id, itemIds.f)) { f =>
        f.children.map(_.id) should not contain placeholderId
        f.children.map(_.id) should contain(captureFolder)
        childCounts(f) should be((Some(5L), Some(true)))
      }
      insideNode(getWorkspaceNodeChildren(paulWorkspace.id, captureFolder)) { folder =>
        folder.children.map(_.id) should contain theSameElementsAs eagerTaskIds
        childCounts(folder) should be((Some(2L), Some(true)))
      }
    }
  }

  test("a capture's folder beyond the children limit is still found, so no stand-in is added") {
    val placeholderId = asUser("paul") { implicit controllers =>
      // sorts after f/g and f/h, so a limit of one cuts it from the response
      createWorkspaceFolderAssertingSuccess(paulWorkspace.id, itemIds.f, "zz capture")
      startCapture(itemIds.f, "zz capture")
    }
    val jobs = remoteIngestStore.getRelevantRemoteIngestJobs(paulWorkspace.id).await()

    insideNode(annotations.getWorkspaceChildren("paul", paulWorkspace.id, Some(itemIds.f), maxChildren = 1, jobs).await()) { f =>
      f.children.map(_.id) should be(List(itemIds.`f/g`))
      f.children.map(_.id) should not contain placeholderId
      childCounts(f) should be((Some(5L), Some(false)))
    }
  }
}
