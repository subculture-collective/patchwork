const publicCatalogPrefix = 'at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/';
const placeId = /^[a-z0-9][a-z0-9-]{0,99}$/;

/** The page of a listing from a public source; other listings have no page of their own. */
export const placePath = (resourceUri: string): string | undefined => {
    const id = resourceUri.startsWith(publicCatalogPrefix) ? resourceUri.slice(publicCatalogPrefix.length) : '';
    return placeId.test(id) ? `/places/${id}` : undefined;
};

export const placeResourceUri = (pathname: string): string | undefined => {
    const id = pathname.startsWith('/places/') ? pathname.slice('/places/'.length) : '';
    return placeId.test(id) ? publicCatalogPrefix + id : undefined;
};
