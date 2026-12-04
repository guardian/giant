import authFetch from "../util/auth/authFetch";
import { objectToParamString } from "../util/UrlParameters";
import { Resource } from "../types/Resource";

export function fetchResource(
  uri: string,
  basic: boolean,
  highlightQuery?: string,
): Promise<Resource> {
  const params = highlightQuery ? { basic, q: highlightQuery } : { basic };

  return authFetch(`/api/resources/${uri}?${objectToParamString(params)}`).then(
    (res) => res.json(),
  );
}

function deleteWithChildrenEndpoint(uri: string) {
  return `/api/blobs/delete-with-children?${new URLSearchParams({ uri })}`;
}

export function fetchAffectedCollections(uri: string): Promise<string[]> {
  return authFetch(deleteWithChildrenEndpoint(uri)).then((res) => res.json());
}

export function deleteWithChildren(uri: string): Promise<Response> {
  return authFetch(deleteWithChildrenEndpoint(uri), { method: "DELETE" });
}
