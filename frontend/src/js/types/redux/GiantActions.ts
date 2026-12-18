import { Token } from "../Token";
import { EmailThread } from "../Email";
import { Collection } from "../Collection";
import { SearchQuery } from "../SearchQuery";
import { SearchResponse } from "../SearchResults";
import { SuggestedField } from "../SuggestedFields";
import { SearchFilter } from "../SearchFilter";
import { Config } from "../Config";
import { Preferences } from "../Preferences";
import { TreeEntry, TreeNode } from "../Tree";
import { WorkspaceMetadata, WorkspaceEntry, Workspace } from "../Workspaces";
import { MimeTypeCoverage } from "../MimeType";
import { ExtractionFailures } from "../ExtractionFailures";
import { UrlParamsState } from "./GiantState";
import { ResourceRange, CommentData, Resource } from "../Resource";
import { PagedDocument } from "../../reducers/pagesReducer";

export enum WorkspacesActionType {
  WORKSPACES_METADATA_GET_RECEIVE = "WORKSPACES_METADATA_GET_RECEIVE",
  WORKSPACE_GET_START = "WORKSPACE_GET_START",
  WORKSPACE_GET_RECEIVE = "WORKSPACE_GET_RECEIVE",
  WORKSPACE_METADATA_RECEIVE = "WORKSPACE_METADATA_RECEIVE",
  SET_SELECTED_ENTRIES = "SET_SELECTED_ENTRIES",
  SET_FOCUSED_ENTRY = "SET_FOCUSED_ENTRY",
  SET_ENTRY_BEING_RENAMED = "SET_ENTRY_BEING_RENAMED",
  SET_NODE_AS_EXPANDED = "SET_NODE_AS_EXPANDED",
  SET_NODES_AS_EXPANDED = "SET_NODES_AS_EXPANDED",
  SET_NODE_AS_COLLAPSED = "SET_NODE_AS_COLLAPSED",
  WORKSPACE_MERGE_NODES = "WORKSPACE_MERGE_NODES",
}

interface TreeNodeAction {
  type:
    | WorkspacesActionType.SET_NODE_AS_EXPANDED
    | WorkspacesActionType.SET_NODE_AS_COLLAPSED;
  node: TreeNode<WorkspaceEntry>;
}

interface TreeNodesAction {
  type: WorkspacesActionType.SET_NODES_AS_EXPANDED;
  entries: TreeNode<WorkspaceEntry>[];
}

interface SelectedEntriesAction {
  type: WorkspacesActionType.SET_SELECTED_ENTRIES;
  entries: TreeEntry<WorkspaceEntry>[];
}

interface FocusedEntryAction {
  type: WorkspacesActionType.SET_FOCUSED_ENTRY;
  entry: TreeEntry<WorkspaceEntry> | null;
}

interface EntryBeingRenamedAction {
  type: WorkspacesActionType.SET_ENTRY_BEING_RENAMED;
  entry: TreeEntry<WorkspaceEntry> | null;
}

interface ReceiveWorkspacesMetadataAction {
  type: WorkspacesActionType.WORKSPACES_METADATA_GET_RECEIVE;
  workspacesMetadata: WorkspaceMetadata[];
}

interface ReceiveWorkspaceAction {
  type: WorkspacesActionType.WORKSPACE_GET_RECEIVE;
  workspace: Workspace | null; // null when clearing current workspace
}

interface StartGetWorkspaceAction {
  type: WorkspacesActionType.WORKSPACE_GET_START;
}

interface ReceiveWorkspaceMetadataAction {
  type: WorkspacesActionType.WORKSPACE_METADATA_RECEIVE;
  metadata: WorkspaceMetadata;
}

interface MergeNodesAction {
  type: WorkspacesActionType.WORKSPACE_MERGE_NODES;
  workspaceId: string;
  nodes: TreeNode<WorkspaceEntry>[];
}

export type WorkspacesAction =
  | TreeNodeAction
  | TreeNodesAction
  | SelectedEntriesAction
  | FocusedEntryAction
  | EntryBeingRenamedAction
  | ReceiveWorkspacesMetadataAction
  | ReceiveWorkspaceAction
  | ReceiveWorkspaceMetadataAction
  | StartGetWorkspaceAction
  | MergeNodesAction;

export enum AppActionType {
  APP_SHOW_ERROR = "APP_SHOW_ERROR",
  APP_SHOW_WARNING = "APP_SHOW_WARNING",
  APP_CLEAR_ERROR = "APP_CLEAR_ERROR",
  APP_CLEAR_WARNING = "APP_CLEAR_WARNING",
  APP_CLEAR_ERRORS = "APP_CLEAR_ERRORS",
  APP_CLEAR_WARNINGS = "APP_CLEAR_WARNINGS",
  APP_SET_CONFIG = "APP_SET_CONFIG",
  APP_SET_PREFERENCES = "APP_SET_PREFERENCES",
}

export interface ErrorAction {
  type: AppActionType.APP_SHOW_ERROR;
  message: string;
  error: unknown;
  receivedAt?: number;
}

export type AppAction =
  | ErrorAction
  | ({ receivedAt: number } & (
      | { type: AppActionType.APP_SHOW_WARNING; message: string }
      | {
          type: AppActionType.APP_CLEAR_ERROR | AppActionType.APP_CLEAR_WARNING;
          index: number;
        }
      | {
          type:
            AppActionType.APP_CLEAR_ERRORS | AppActionType.APP_CLEAR_WARNINGS;
        }
      | { type: AppActionType.APP_SET_CONFIG; config: Config }
      | { type: AppActionType.APP_SET_PREFERENCES; preferences: Preferences }
    ));

export enum MetricsActionType {
  MIMETYPE_COVERAGE_GET_RECEIVE = "MIMETYPE_COVERAGE_GET_RECEIVE",
  EXTRACTION_FAILURES_GET_RECEIVE = "EXTRACTION_FAILURES_GET_RECEIVE",
}

interface ReceiveMimeTypeCoverageAction {
  type: MetricsActionType.MIMETYPE_COVERAGE_GET_RECEIVE;
  mimetypeCoverage: MimeTypeCoverage[];
}

interface ReceiveExtractionFailuresAction {
  type: MetricsActionType.EXTRACTION_FAILURES_GET_RECEIVE;
  extractionFailures: ExtractionFailures;
}

export type MetricsAction =
  ReceiveMimeTypeCoverageAction | ReceiveExtractionFailuresAction;

export enum UrlParamsActionType {
  SEARCHQUERY_FILTERS_UPDATE = "SEARCHQUERY_FILTERS_UPDATE",
  SEARCHQUERY_TEXT_UPDATE = "SEARCHQUERY_TEXT_UPDATE",
  SEARCHQUERY_PAGE_UPDATE = "SEARCHQUERY_PAGE_UPDATE",
  SEARCHQUERY_PAGE_SIZE_UPDATE = "SEARCHQUERY_PAGE_SIZE_UPDATE",
  SEARCHQUERY_SORT_BY_UPDATE = "SEARCHQUERY_SORT_BY_UPDATE",
  SET_RESOURCE_VIEW = "SET_RESOURCE_VIEW",
  SET_DETAILS_VIEW = "SET_DETAILS_VIEW",
  SET_CURRENT_HIGHLIGHT_IN_URL = "SET_CURRENT_HIGHLIGHT_IN_URL",
  URLPARAMS_UPDATE = "URLPARAMS_UPDATE",
  SET_INGESTION_EVENTS_WORKSPACE_IN_URL = "SET_INGESTION_EVENTS_WORKSPACE_IN_URL",
  SET_INGESTION_EVENTS_COLLECTION_IN_URL = "SET_INGESTION_EVENTS_COLLECTION_IN_URL",
  SET_INGESTION_EVENTS_INGESTION_IN_URL = "SET_INGESTION_EVENTS_INGESTION_IN_URL",
}

interface SearchQueryFiltersUpdateType {
  type: UrlParamsActionType.SEARCHQUERY_FILTERS_UPDATE;
  filters: any;
}
interface SearchQueryTextUpdateType {
  type: UrlParamsActionType.SEARCHQUERY_TEXT_UPDATE;
  text: any;
}
interface SearchQueryPageUpdateType {
  type: UrlParamsActionType.SEARCHQUERY_PAGE_UPDATE;
  page: string;
}
interface SearchQueryPageSizeUpdateType {
  type: UrlParamsActionType.SEARCHQUERY_PAGE_SIZE_UPDATE;
  pageSize: string;
}
interface SearchQuerySortByUpdateType {
  type: UrlParamsActionType.SEARCHQUERY_SORT_BY_UPDATE;
  sortBy: any;
}
interface SetResourceViewType {
  type: UrlParamsActionType.SET_RESOURCE_VIEW;
  view: any;
}
interface SetDetailsViewType {
  type: UrlParamsActionType.SET_DETAILS_VIEW;
  view: any;
}
interface SetCurrentHighlightInUrl {
  type: UrlParamsActionType.SET_CURRENT_HIGHLIGHT_IN_URL;
  highlight: string;
}
interface UrlParamsUpdateType {
  type: UrlParamsActionType.URLPARAMS_UPDATE;
  query: UrlParamsState;
}
interface SetIngestionEventsWorkspaceInUrl {
  type: UrlParamsActionType.SET_INGESTION_EVENTS_WORKSPACE_IN_URL;
  currentWorkspace: string;
}

interface SetIngestionEventsCollectionInUrl {
  type: UrlParamsActionType.SET_INGESTION_EVENTS_COLLECTION_IN_URL;
  currentCollection: string;
}

interface SetIngestionEventsIngestionInUrl {
  type: UrlParamsActionType.SET_INGESTION_EVENTS_INGESTION_IN_URL;
  currentIngestion: string;
}

export enum HighlightsActionType {
  UPDATE_HIGHLIGHTS = "UPDATE_HIGHLIGHTS",
}

export interface UpdateHighlightsAction {
  type: HighlightsActionType.UPDATE_HIGHLIGHTS;
  resourceUri: string;
  searchQuery: string;
  view: string;
  currentHighlight: number;
}

export type HighlightsAction = UpdateHighlightsAction;

export type UrlParamsAction =
  | SearchQueryFiltersUpdateType
  | SearchQueryTextUpdateType
  | SearchQueryPageUpdateType
  | SearchQueryPageSizeUpdateType
  | SearchQuerySortByUpdateType
  | SetResourceViewType
  | SetDetailsViewType
  | SetCurrentHighlightInUrl
  | UrlParamsUpdateType
  | SetIngestionEventsWorkspaceInUrl
  | SetIngestionEventsCollectionInUrl
  | SetIngestionEventsIngestionInUrl;

export enum UserActionType {
  CREATE_USER_REQUEST = "CREATE_USER_REQUEST",
  CREATE_USER_RECEIVE = "CREATE_USER_RECEIVE",
  CREATE_USER_ERROR = "CREATE_USER_ERROR",
  LIST_USERS_REQUEST = "LIST_USERS_REQUEST",
  LIST_USERS_RECEIVE = "LIST_USERS_RECEIVE",
  LIST_USERS_ERROR = "LIST_USERS_ERROR",
}

interface RequestCreateUser {
  type: UserActionType.CREATE_USER_REQUEST;
  username: string;
  receivedAt: number;
}

interface ReceiveCreateUser {
  type: UserActionType.CREATE_USER_RECEIVE;
  username: string;
  receivedAt: number;
}

interface ErrorReceivingCreateUser {
  type: UserActionType.CREATE_USER_ERROR;
  message: string;
  error: string;
  receivedAt: number;
}

interface RequestListUsers {
  type: UserActionType.LIST_USERS_REQUEST;
  receivedAt: number;
}

interface ReceiveListUsers {
  type: UserActionType.LIST_USERS_RECEIVE;
  users: string[];
  receivedAt: number;
}

interface ErrorReceivingListUsers {
  type: UserActionType.LIST_USERS_ERROR;
  message: string;
  error: string;
  receivedAt: number;
}

export type UserAction =
  | RequestCreateUser
  | ReceiveCreateUser
  | ErrorReceivingCreateUser
  | RequestListUsers
  | ReceiveListUsers
  | ErrorReceivingListUsers;

export enum ExpandedFiltersActionType {
  SET_FILTER_EXPANSION_STATE = "SET_FILTER_EXPANSION_STATE",
}

interface SetFilterExpansionState {
  type: ExpandedFiltersActionType.SET_FILTER_EXPANSION_STATE;
  key: string;
  isExpanded: boolean;
}

export type ExpandedFiltersAction = SetFilterExpansionState;

export enum ResourceActionType {
  GET_RECEIVE = "RESOURCE_GET_RECEIVE",
  RESET_RESOURCE = "RESET_RESOURCE",
  SET_COMMENTS = "RESOURCE_SET_COMMENTS",
  SET_SELECTION = "RESOURCE_SET_SELECTION",
  PENDING_SCROLL_TO_COMMENT = "RESOURCE_PENDING_SCROLL_TO_COMMENT",
}

export type ResourceAction =
  | { type: ResourceActionType.GET_RECEIVE; resource: Resource }
  | { type: ResourceActionType.RESET_RESOURCE }
  | { type: ResourceActionType.SET_COMMENTS; comments: CommentData[] }
  | { type: ResourceActionType.SET_SELECTION; selection?: ResourceRange }
  | {
      type: ResourceActionType.PENDING_SCROLL_TO_COMMENT;
      commentId: string | null;
    };

export enum LoadingStateActionType {
  SET_RESOURCE_LOADING_STATE = "SET_RESOURCE_LOADING_STATE",
}

export type LoadingStateAction = {
  type: LoadingStateActionType.SET_RESOURCE_LOADING_STATE;
  isLoadingResource: boolean;
};

export enum PagesActionType {
  SET_CURRENT_HIGHLIGHT_ID = "SET_CURRENT_HIGHLIGHT_ID",
  SET_PAGES = "SET_PAGES",
  SEARCH_HIGHLIGHT_MOUNTED = "SEARCH_HIGHLIGHT_MOUNTED",
  RESET_PAGES = "RESET_PAGES",
}

export type PagesAction =
  | { type: PagesActionType.SET_CURRENT_HIGHLIGHT_ID; newHighlightId: string }
  | { type: PagesActionType.SET_PAGES; doc: PagedDocument }
  | {
      type: PagesActionType.SEARCH_HIGHLIGHT_MOUNTED;
      id: string;
      element: HTMLElement;
    }
  | { type: PagesActionType.RESET_PAGES };

export type FiltersAction = { receivedAt: number } & (
  | { type: "FILTERS_GET_REQUEST" }
  | { type: "FILTERS_GET_RECEIVE"; filters: SearchFilter[] }
);

export type SearchAction = { receivedAt: number } & (
  | { type: "SEARCH_GET_REQUEST"; query: SearchQuery }
  | {
      type: "SEARCH_GET_RECEIVE";
      query: SearchQuery;
      searchResults: SearchResponse;
    }
  | { type: "SEARCH_CLEAR" | "SEARCH_FAILURE" }
  | { type: "SUGGESTED_FIELDS_GET_RECEIVE"; fields: SuggestedField[] }
);

export type CollectionAction = { receivedAt: number } & (
  | { type: "COLLECTIONS_GET_REQUEST" }
  | { type: "COLLECTION_GET_REQUEST"; uri: string }
  | { type: "COLLECTIONS_GET_RECEIVE"; collections: Collection[] }
  | { type: "COLLECTION_GET_RECEIVE"; collection: Collection }
);

export type EmailAction = {
  type: "EMAIL_THREAD_RECEIVE";
  uri: string;
  timeline: EmailThread;
  receivedAt: number;
};

export type AuthAction = { receivedAt: number } & (
  | { type: "AUTH_TOKEN_GET_REQUEST"; username: string }
  | {
      type: "AUTH_TOKEN_GET_RECEIVE";
      header: string;
      jwtToken: string;
      token: Token;
    }
  | { type: "AUTH_REQUIRE_2FA" | "AUTH_FORBIDDEN"; message: string }
  | { type: "AUTH_REQUIRE_PANDA"; url: string }
  | {
      type: "AUTH_TOKEN_SHOW_ERROR";
      username: string;
      message: string;
      error: unknown;
    }
  | {
      type:
        | "AUTH_TOKEN_INVALIDATION_REQUEST"
        | "AUTH_TOKEN_INVALIDATION_RECEIVE"
        | "AUTH_FETCH_UNAUTHORISED"
        | "AUTH_SESSION_KEEPALIVE_REQUEST"
        | "AUTH_SESSION_KEEPALIVE_RECEIVE";
    }
  | {
      type: "AUTH_TOKEN_INVALIDATION_ERROR" | "AUTH_SESSION_KEEPALIVE_ERROR";
      message: string;
      error: unknown;
    }
);

export type GiantAction =
  | AuthAction
  | EmailAction
  | CollectionAction
  | SearchAction
  | FiltersAction
  | WorkspacesAction
  | AppAction
  | MetricsAction
  | UrlParamsAction
  | HighlightsAction
  | UserAction
  | ExpandedFiltersAction
  | ResourceAction
  | LoadingStateAction
  | PagesAction;
