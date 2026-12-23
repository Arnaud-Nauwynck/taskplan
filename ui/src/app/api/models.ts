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
  /** Body fields of the type. */
  [field: string]: unknown;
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

/** The fields to change: body fields, labels and expireTime. */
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
  /** Body fields of the type. */
  [field: string]: unknown;
}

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
  /** Body fields of the type. */
  [field: string]: unknown;
}

/** Input to create it. Task_Body has the full rules of the body. */
export interface TaskCreate {
  labels?: Record<string, string>;
  /** From this time on the resource is absent. */
  expireTime?: string;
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
