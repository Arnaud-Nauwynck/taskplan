// Generated from api/openapi.json by `make codegen`. Do not edit.

/** A resource of any type: the system fields, plus the body fields of its type. */
export interface Resource {
  type: string;
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** An owner of a resource. */
export interface OwnerReference {
  type: string;
  id: string;
}

export interface ResourceChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: Resource;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type AnyEvent = ResourceChange | Bookmark | WatchError;

export interface ResourceList {
  items: Resource[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

/** Everything up to version was delivered: resume from it. */
export interface Bookmark {
  event: "BOOKMARK";
  version: number;
}

/** The watch cannot be resumed: list again. The stream ends after it. */
export interface WatchError {
  event: "ERROR";
  error: {
    code: string;
    status: number;
    title: string;
    detail: string;
  };
}

/** The fields to change: body fields, labels, expireTime, ownerReferences and finalizers. */
export type MergePatch = Record<string, unknown>;

export interface ServerInfo {
  /** Server build version. */
  version: string;
  apiVersions: string[];
  /** IANA timezone of day ids. */
  timezone: string;
  /** The server's current day in that timezone. */
  today: string;
  /** Revision of the last write. */
  revision: number;
  /** The UI's OpenID Connect client; absent when no issuer is configured. */
  oidc?: OidcClient;
}

export interface OidcClient {
  /** Issuer URI of the provider. */
  issuer: string;
  /** Public client id of the UI. */
  clientId: string;
}

/** An error (RFC 9457). Some codes add members of their own. */
export interface Problem {
  type: string;
  title: string;
  status: number;
  detail?: string;
  instance?: string;
  /** Stable error code to switch on. New codes may be added. */
  code: string;
  /** The offending places of the request body. */
  errors?: {
      /** JSON pointer. */
      pointer: string;
      message: string;
    }[];
  /** type/plan/id concerned. */
  resourceKey?: string;
}

/** A plan: a container of resources. Its id is its dotted path. */
export interface Plan {
  type: "plan";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. Plan_Body has the full rules of the body. */
export interface PlanCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. Plan_Body has the full rules of the body. */
export interface PlanReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** A resource of type admission-hook. */
export interface AdmissionHook {
  type: "admission-hook";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  mode: "mutating" | "validating";
  match: {
    types: string[];
    verbs?: ("create" | "update" | "patch" | "delete")[];
    labelSelector?: string;
  };
  expression?: string;
  webhook?: {
    url: string;
    caBundle?: string;
    timeout?: string;
  };
  builtin?: string;
  message?: string;
  order?: number;
  failurePolicy: "fail" | "ignore";
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. AdmissionHook_Body has the full rules of the body. */
export interface AdmissionHookCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  mode: "mutating" | "validating";
  match: {
    types: string[];
    verbs?: ("create" | "update" | "patch" | "delete")[];
    labelSelector?: string;
  };
  expression?: string;
  webhook?: {
    url: string;
    caBundle?: string;
    timeout?: string;
  };
  builtin?: string;
  message?: string;
  order?: number;
  failurePolicy: "fail" | "ignore";
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. AdmissionHook_Body has the full rules of the body. */
export interface AdmissionHookReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  mode: "mutating" | "validating";
  match: {
    types: string[];
    verbs?: ("create" | "update" | "patch" | "delete")[];
    labelSelector?: string;
  };
  expression?: string;
  webhook?: {
    url: string;
    caBundle?: string;
    timeout?: string;
  };
  builtin?: string;
  message?: string;
  order?: number;
  failurePolicy: "fail" | "ignore";
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface AdmissionHookList {
  items: AdmissionHook[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface AdmissionHookChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: AdmissionHook;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type AdmissionHookEvent = AdmissionHookChange | Bookmark | WatchError;

/** A resource of type api-key. */
export interface ApiKey {
  type: "api-key";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  serviceAccount: string;
  prefix?: string;
  secretHash?: string;
  lastUsedTime?: string;
  roles?: string[];
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. ApiKey_Body has the full rules of the body. */
export interface ApiKeyCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  serviceAccount: string;
  prefix?: string;
  secretHash?: string;
  lastUsedTime?: string;
  roles?: string[];
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. ApiKey_Body has the full rules of the body. */
export interface ApiKeyReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  serviceAccount: string;
  prefix?: string;
  secretHash?: string;
  lastUsedTime?: string;
  roles?: string[];
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface ApiKeyList {
  items: ApiKey[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface ApiKeyChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: ApiKey;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type ApiKeyEvent = ApiKeyChange | Bookmark | WatchError;

/** A resource of type artifact. */
export interface Artifact {
  type: "artifact";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  taskrun?: string;
  task?: string;
  kind: "log" | "transcript" | "diff" | "file";
  contentType: string;
  contentEncoding?: "base64";
  content?: string;
  contentRef?: string;
  chunk?: number;
  size?: number;
  sha256?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. Artifact_Body has the full rules of the body. */
export interface ArtifactCreate {
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  taskrun?: string;
  task?: string;
  kind: "log" | "transcript" | "diff" | "file";
  contentType: string;
  contentEncoding?: "base64";
  content?: string;
  contentRef?: string;
  chunk?: number;
  size?: number;
  sha256?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. Artifact_Body has the full rules of the body. */
export interface ArtifactReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  taskrun?: string;
  task?: string;
  kind: "log" | "transcript" | "diff" | "file";
  contentType: string;
  contentEncoding?: "base64";
  content?: string;
  contentRef?: string;
  chunk?: number;
  size?: number;
  sha256?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface ArtifactList {
  items: Artifact[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface ArtifactChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: Artifact;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type ArtifactEvent = ArtifactChange | Bookmark | WatchError;

/** A resource of type comment. */
export interface Comment {
  type: "comment";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  task: string;
  kind?: "comment" | "context";
  body: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. Comment_Body has the full rules of the body. */
export interface CommentCreate {
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  task: string;
  kind?: "comment" | "context";
  body: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. Comment_Body has the full rules of the body. */
export interface CommentReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  task: string;
  kind?: "comment" | "context";
  body: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface CommentList {
  items: Comment[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface CommentChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: Comment;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type CommentEvent = CommentChange | Bookmark | WatchError;

/** A resource of type lease. */
export interface Lease {
  type: "lease";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  resourceType: "task" | "workspace" | "operator";
  holder?: string;
  agent?: string;
  ttl?: string;
  workspace?: string;
  acquiredTime?: string;
  renewTime?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. Lease_Body has the full rules of the body. */
export interface LeaseCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  resourceType: "task" | "workspace" | "operator";
  holder?: string;
  agent?: string;
  ttl?: string;
  workspace?: string;
  acquiredTime?: string;
  renewTime?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. Lease_Body has the full rules of the body. */
export interface LeaseReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  resourceType: "task" | "workspace" | "operator";
  holder?: string;
  agent?: string;
  ttl?: string;
  workspace?: string;
  acquiredTime?: string;
  renewTime?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface LeaseList {
  items: Lease[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface LeaseChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: Lease;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type LeaseEvent = LeaseChange | Bookmark | WatchError;

/** A resource of type role. */
export interface Role {
  type: "role";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  description?: string;
  rules: ({
      types: string[];
      verbs: ("*" | "get" | "list" | "watch" | "create" | "update" | "patch" | "delete" | "set-privileged-fields" | "bind" | "manage-security" | "impersonate" | "lead-operator")[];
    })[];
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. Role_Body has the full rules of the body. */
export interface RoleCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  description?: string;
  rules: ({
      types: string[];
      verbs: ("*" | "get" | "list" | "watch" | "create" | "update" | "patch" | "delete" | "set-privileged-fields" | "bind" | "manage-security" | "impersonate" | "lead-operator")[];
    })[];
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. Role_Body has the full rules of the body. */
export interface RoleReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  description?: string;
  rules: ({
      types: string[];
      verbs: ("*" | "get" | "list" | "watch" | "create" | "update" | "patch" | "delete" | "set-privileged-fields" | "bind" | "manage-security" | "impersonate" | "lead-operator")[];
    })[];
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface RoleList {
  items: Role[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface RoleChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: Role;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type RoleEvent = RoleChange | Bookmark | WatchError;

/** A resource of type role-binding. */
export interface RoleBinding {
  type: "role-binding";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  subjects: ({
      kind: "user" | "group" | "service-account" | "system";
      name: string;
    })[];
  roleRef: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. RoleBinding_Body has the full rules of the body. */
export interface RoleBindingCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  subjects: ({
      kind: "user" | "group" | "service-account" | "system";
      name: string;
    })[];
  roleRef: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. RoleBinding_Body has the full rules of the body. */
export interface RoleBindingReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  subjects: ({
      kind: "user" | "group" | "service-account" | "system";
      name: string;
    })[];
  roleRef: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface RoleBindingList {
  items: RoleBinding[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface RoleBindingChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: RoleBinding;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type RoleBindingEvent = RoleBindingChange | Bookmark | WatchError;

/** A resource of type service-account. */
export interface ServiceAccount {
  type: "service-account";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  description?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. ServiceAccount_Body has the full rules of the body. */
export interface ServiceAccountCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  description?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. ServiceAccount_Body has the full rules of the body. */
export interface ServiceAccountReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  description?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface ServiceAccountList {
  items: ServiceAccount[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface ServiceAccountChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: ServiceAccount;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type ServiceAccountEvent = ServiceAccountChange | Bookmark | WatchError;

/** A resource of type task. */
export interface Task {
  type: "task";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  title: string;
  spec: string;
  status?: "backlog" | "unstarted" | "started" | "completed" | "canceled";
  preprompt?: string;
  contextCommands?: string[];
  shellCommand?: string;
  outputSummary?: string;
  outputFiles?: string[];
  outputRefs?: ({
      kind: "branch" | "pullRequest" | "artifact" | "url";
      ref: string;
    })[];
  closeReason?: "done" | "wontdo" | "duplicate";
  kind?: string;
  priority?: number;
  size?: "XS" | "S" | "M" | "L" | "XL" | number;
  estimatedDuration?: string;
  estimatedDifficulty?: number;
  maxAttempts?: number;
  notBefore?: string;
  timeout?: string;
  workspaceSelector?: Record<string, string>;
  paths?: string[];
  workspace?: string;
  parent?: string;
  blockedBy?: string[];
  relatedTo?: string[];
  duplicateOf?: string;
  discoveredFrom?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. Task_Body has the full rules of the body. */
export interface TaskCreate {
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  title: string;
  spec: string;
  status?: "backlog" | "unstarted" | "started" | "completed" | "canceled";
  preprompt?: string;
  contextCommands?: string[];
  shellCommand?: string;
  outputSummary?: string;
  outputFiles?: string[];
  outputRefs?: ({
      kind: "branch" | "pullRequest" | "artifact" | "url";
      ref: string;
    })[];
  closeReason?: "done" | "wontdo" | "duplicate";
  kind?: string;
  priority?: number;
  size?: "XS" | "S" | "M" | "L" | "XL" | number;
  estimatedDuration?: string;
  estimatedDifficulty?: number;
  maxAttempts?: number;
  notBefore?: string;
  timeout?: string;
  workspaceSelector?: Record<string, string>;
  paths?: string[];
  workspace?: string;
  parent?: string;
  blockedBy?: string[];
  relatedTo?: string[];
  duplicateOf?: string;
  discoveredFrom?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. Task_Body has the full rules of the body. */
export interface TaskReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  title: string;
  spec: string;
  status?: "backlog" | "unstarted" | "started" | "completed" | "canceled";
  preprompt?: string;
  contextCommands?: string[];
  shellCommand?: string;
  outputSummary?: string;
  outputFiles?: string[];
  outputRefs?: ({
      kind: "branch" | "pullRequest" | "artifact" | "url";
      ref: string;
    })[];
  closeReason?: "done" | "wontdo" | "duplicate";
  kind?: string;
  priority?: number;
  size?: "XS" | "S" | "M" | "L" | "XL" | number;
  estimatedDuration?: string;
  estimatedDifficulty?: number;
  maxAttempts?: number;
  notBefore?: string;
  timeout?: string;
  workspaceSelector?: Record<string, string>;
  paths?: string[];
  workspace?: string;
  parent?: string;
  blockedBy?: string[];
  relatedTo?: string[];
  duplicateOf?: string;
  discoveredFrom?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface TaskList {
  items: Task[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface TaskChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: Task;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type TaskEvent = TaskChange | Bookmark | WatchError;

/** A resource of type taskrun. */
export interface Taskrun {
  type: "taskrun";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  task?: string;
  workspace: string;
  executor: "prompt" | "shell" | "container";
  command: string;
  access: "readWrite" | "readOnly";
  phase: "pending" | "running" | "succeeded" | "failed" | "canceled";
  agent?: string;
  startTime?: string;
  endTime?: string;
  exitCode?: number;
  reason?: "timeout" | "stuck" | "error" | "canceled" | "contextCommandFailed" | "contextCommandDenied";
  outputRef?: string;
  model?: string;
  inputTokens?: number;
  outputTokens?: number;
  costUsd?: number;
  durationMs?: number;
  traceId?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. Taskrun_Body has the full rules of the body. */
export interface TaskrunCreate {
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  task?: string;
  workspace: string;
  executor: "prompt" | "shell" | "container";
  command: string;
  access: "readWrite" | "readOnly";
  phase: "pending" | "running" | "succeeded" | "failed" | "canceled";
  agent?: string;
  startTime?: string;
  endTime?: string;
  exitCode?: number;
  reason?: "timeout" | "stuck" | "error" | "canceled" | "contextCommandFailed" | "contextCommandDenied";
  outputRef?: string;
  model?: string;
  inputTokens?: number;
  outputTokens?: number;
  costUsd?: number;
  durationMs?: number;
  traceId?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. Taskrun_Body has the full rules of the body. */
export interface TaskrunReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  task?: string;
  workspace: string;
  executor: "prompt" | "shell" | "container";
  command: string;
  access: "readWrite" | "readOnly";
  phase: "pending" | "running" | "succeeded" | "failed" | "canceled";
  agent?: string;
  startTime?: string;
  endTime?: string;
  exitCode?: number;
  reason?: "timeout" | "stuck" | "error" | "canceled" | "contextCommandFailed" | "contextCommandDenied";
  outputRef?: string;
  model?: string;
  inputTokens?: number;
  outputTokens?: number;
  costUsd?: number;
  durationMs?: number;
  traceId?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface TaskrunList {
  items: Taskrun[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface TaskrunChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: Taskrun;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type TaskrunEvent = TaskrunChange | Bookmark | WatchError;

/** A resource of type type. */
export interface Type {
  type: "type";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. Type_Body has the full rules of the body. */
export interface TypeCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. Type_Body has the full rules of the body. */
export interface TypeReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface TypeList {
  items: Type[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface TypeChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: Type;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type TypeEvent = TypeChange | Bookmark | WatchError;

/** A resource of type view. */
export interface View {
  type: "view";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  targetType: string;
  labelSelector?: string;
  fieldSelector?: string;
  q?: string;
  sort?: string;
  columns?: string[];
  display?: "grid" | "board" | "dag";
  shared?: boolean;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. View_Body has the full rules of the body. */
export interface ViewCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  targetType: string;
  labelSelector?: string;
  fieldSelector?: string;
  q?: string;
  sort?: string;
  columns?: string[];
  display?: "grid" | "board" | "dag";
  shared?: boolean;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. View_Body has the full rules of the body. */
export interface ViewReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  targetType: string;
  labelSelector?: string;
  fieldSelector?: string;
  q?: string;
  sort?: string;
  columns?: string[];
  display?: "grid" | "board" | "dag";
  shared?: boolean;
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface ViewList {
  items: View[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface ViewChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: View;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type ViewEvent = ViewChange | Bookmark | WatchError;

/** A resource of type webhook-subscription. */
export interface WebhookSubscription {
  type: "webhook-subscription";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  url: string;
  secret?: string;
  types: string[];
  events?: ("ADDED" | "MODIFIED" | "DELETED")[];
  labelSelector?: string;
  active?: boolean;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. WebhookSubscription_Body has the full rules of the body. */
export interface WebhookSubscriptionCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  url: string;
  secret?: string;
  types: string[];
  events?: ("ADDED" | "MODIFIED" | "DELETED")[];
  labelSelector?: string;
  active?: boolean;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. WebhookSubscription_Body has the full rules of the body. */
export interface WebhookSubscriptionReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  url: string;
  secret?: string;
  types: string[];
  events?: ("ADDED" | "MODIFIED" | "DELETED")[];
  labelSelector?: string;
  active?: boolean;
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface WebhookSubscriptionList {
  items: WebhookSubscription[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface WebhookSubscriptionChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: WebhookSubscription;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type WebhookSubscriptionEvent = WebhookSubscriptionChange | Bookmark | WatchError;

/** A resource of type workspace. */
export interface Workspace {
  type: "workspace";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  host: string;
  path: string;
  repository: string;
  baseRef: string;
  submodules?: "all" | string[];
  sparsePaths?: string[];
  executors: ("shell" | "container" | "prompt")[];
  phase: "provisioning" | "idle" | "busy" | "cleaning" | "draining" | "broken";
  drainReason?: "runnerShutdown";
  usage?: {
    readWrite?: string | null;
    readOnly?: string[];
  };
  lastHeartbeatTime: string;
  reuseCount?: number;
  message?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. Workspace_Body has the full rules of the body. */
export interface WorkspaceCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  host: string;
  path: string;
  repository: string;
  baseRef: string;
  submodules?: "all" | string[];
  sparsePaths?: string[];
  executors: ("shell" | "container" | "prompt")[];
  phase: "provisioning" | "idle" | "busy" | "cleaning" | "draining" | "broken";
  drainReason?: "runnerShutdown";
  usage?: {
    readWrite?: string | null;
    readOnly?: string[];
  };
  lastHeartbeatTime: string;
  reuseCount?: number;
  message?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. Workspace_Body has the full rules of the body. */
export interface WorkspaceReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  host: string;
  path: string;
  repository: string;
  baseRef: string;
  submodules?: "all" | string[];
  sparsePaths?: string[];
  executors: ("shell" | "container" | "prompt")[];
  phase: "provisioning" | "idle" | "busy" | "cleaning" | "draining" | "broken";
  drainReason?: "runnerShutdown";
  usage?: {
    readWrite?: string | null;
    readOnly?: string[];
  };
  lastHeartbeatTime: string;
  reuseCount?: number;
  message?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface WorkspaceList {
  items: Workspace[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface WorkspaceChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: Workspace;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type WorkspaceEvent = WorkspaceChange | Bookmark | WatchError;

/** A resource of type workspace-pool. */
export interface WorkspacePool {
  type: "workspace-pool";
  /** Dotted path of the owning plan. */
  plan: string;
  id: string;
  /** Revision of the last write. */
  version: number;
  createdTime: string;
  updatedTime: string;
  createdBy: string;
  updatedBy: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  /** Set by a delete while finalizers remain; set by the server only. */
  deletionTime?: string;
  template: {
    repository: string;
    baseRef: string;
    submodules?: "all" | string[];
    sparsePaths?: string[];
    setupCommands?: string[];
    cachePaths?: string[];
    pushRemote?: string;
    labels?: Record<string, string>;
    executors?: ("shell" | "container" | "prompt")[];
  };
  hostSelector?: Record<string, string>;
  mode?: "push" | "pull";
  contextCommandAllowlist?: string[];
  executorConfig?: {
    prompt?: {
      command?: string[];
      onContextFailure?: "fail" | "continue";
      prices?: Record<string, {
          inputUsdPerMillion: number;
          outputUsdPerMillion: number;
        }>;
    };
  };
  min: number;
  max: number;
  minIdle?: number;
  idleTimeout?: string;
  shutdownGracePeriod?: string;
  maxReuses?: number;
  runTimeout?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. WorkspacePool_Body has the full rules of the body. */
export interface WorkspacePoolCreate {
  /** The id. */
  id: string;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  template: {
    repository: string;
    baseRef: string;
    submodules?: "all" | string[];
    sparsePaths?: string[];
    setupCommands?: string[];
    cachePaths?: string[];
    pushRemote?: string;
    labels?: Record<string, string>;
    executors?: ("shell" | "container" | "prompt")[];
  };
  hostSelector?: Record<string, string>;
  mode?: "push" | "pull";
  contextCommandAllowlist?: string[];
  executorConfig?: {
    prompt?: {
      command?: string[];
      onContextFailure?: "fail" | "continue";
      prices?: Record<string, {
          inputUsdPerMillion: number;
          outputUsdPerMillion: number;
        }>;
    };
  };
  min: number;
  max: number;
  minIdle?: number;
  idleTimeout?: string;
  shutdownGracePeriod?: string;
  maxReuses?: number;
  runTimeout?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** The whole new state; fields left out are removed. WorkspacePool_Body has the full rules of the body. */
export interface WorkspacePoolReplace {
  /** The version to replace, when If-Match is not sent. */
  version?: number;
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
  /** The resources that own this one. */
  ownerReferences?: OwnerReference[];
  /** Names that block the removal of a deleted resource until they are removed. */
  finalizers?: string[];
  template: {
    repository: string;
    baseRef: string;
    submodules?: "all" | string[];
    sparsePaths?: string[];
    setupCommands?: string[];
    cachePaths?: string[];
    pushRemote?: string;
    labels?: Record<string, string>;
    executors?: ("shell" | "container" | "prompt")[];
  };
  hostSelector?: Record<string, string>;
  mode?: "push" | "pull";
  contextCommandAllowlist?: string[];
  executorConfig?: {
    prompt?: {
      command?: string[];
      onContextFailure?: "fail" | "continue";
      prices?: Record<string, {
          inputUsdPerMillion: number;
          outputUsdPerMillion: number;
        }>;
    };
  };
  min: number;
  max: number;
  minIdle?: number;
  idleTimeout?: string;
  shutdownGracePeriod?: string;
  maxReuses?: number;
  runTimeout?: string;
  /** Body fields of the type. */
  [field: string]: unknown;
}

export interface WorkspacePoolList {
  items: WorkspacePool[];
  /** Revision of the list: watch from it to follow later changes. */
  version: number;
  /** Token of the next page, null on the last one. */
  continue: string | null;
}

export interface WorkspacePoolChange {
  event: "ADDED" | "MODIFIED" | "DELETED";
  /** Revision of the change: resume from it. */
  version: number;
  /** State after the change; the last state for DELETED. */
  object: WorkspacePool;
}

/** One event of a watch. Ignore events of an unknown kind. */
export type WorkspacePoolEvent = WorkspacePoolChange | Bookmark | WatchError;
