package android.net

import android.os.Parcel

/** Minimal JVM-test URI; android.jar static factories intentionally throw outside a device. */
class TestUri(private val raw: String) : Uri() {
    override fun isHierarchical() = true
    override fun isRelative() = !raw.contains(':')
    override fun getScheme(): String? = raw.substringBefore(':', "").takeIf(String::isNotEmpty)
    override fun getSchemeSpecificPart() = raw.substringAfter(':', raw)
    override fun getEncodedSchemeSpecificPart() = schemeSpecificPart
    override fun getAuthority(): String? = raw.substringAfter("://", "").substringBefore('/').takeIf(String::isNotEmpty)
    override fun getEncodedAuthority() = authority
    override fun getUserInfo(): String? = null
    override fun getEncodedUserInfo(): String? = null
    override fun getHost() = authority
    override fun getPort() = -1
    override fun getPath(): String? = raw.substringAfter("://", "").substringAfter('/', "").let { "/$it" }
    override fun getEncodedPath() = path
    override fun getQuery(): String? = null
    override fun getEncodedQuery(): String? = null
    override fun getFragment(): String? = null
    override fun getEncodedFragment(): String? = null
    override fun getPathSegments(): List<String> = path.orEmpty().split('/').filter(String::isNotEmpty)
    override fun getLastPathSegment(): String? = pathSegments.lastOrNull()
    override fun equals(other: Any?): Boolean = other is TestUri && raw == other.raw
    override fun hashCode(): Int = raw.hashCode()
    override fun toString() = raw
    override fun buildUpon(): Builder = throw UnsupportedOperationException("Not needed by JVM tests")
    override fun describeContents() = 0
    override fun writeToParcel(dest: Parcel, flags: Int) = Unit
}
