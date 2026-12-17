package android.net

import android.os.Parcel
import com.kantv.app.playback.withoutAndroidConstructor

/** The local unit-test android.jar throws from Uri.parse and from its package-private constructor. */
internal class FixtureUri private constructor() : Uri() {
    private lateinit var value: String

    companion object {
        fun of(value: String): Uri = withoutAndroidConstructor(FixtureUri::class.java).also { it.value = value }
    }

    override fun toString() = value
    override fun getScheme() = value.substringBefore(':')
    override fun isRelative() = false
    override fun isHierarchical() = true
    override fun getSchemeSpecificPart(): String = error("unused")
    override fun getEncodedSchemeSpecificPart(): String = error("unused")
    override fun getAuthority(): String = error("unused")
    override fun getEncodedAuthority(): String = error("unused")
    override fun getUserInfo(): String = error("unused")
    override fun getEncodedUserInfo(): String = error("unused")
    override fun getHost(): String = error("unused")
    override fun getPort(): Int = error("unused")
    override fun getPath(): String = error("unused")
    override fun getEncodedPath(): String = error("unused")
    override fun getQuery(): String = error("unused")
    override fun getEncodedQuery(): String = error("unused")
    override fun getFragment(): String = error("unused")
    override fun getEncodedFragment(): String = error("unused")
    override fun getPathSegments(): List<String> = error("unused")
    override fun getLastPathSegment(): String = error("unused")
    override fun buildUpon(): Builder = error("unused")
    override fun describeContents(): Int = error("unused")
    override fun writeToParcel(dest: Parcel, flags: Int) = error("unused")
}
