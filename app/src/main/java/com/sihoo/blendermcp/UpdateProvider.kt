package com.sihoo.blendermcp

import android.content.*
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.database.Cursor
import java.io.File

class UpdateProvider: ContentProvider() {
    override fun onCreate()=true
    override fun getType(uri:Uri)="application/vnd.android.package-archive"
    override fun openFile(uri:Uri,mode:String):ParcelFileDescriptor {
        val name=requireNotNull(uri.lastPathSegment)
        require(mode=="r" && uri.pathSegments.size==1 && name.matches(Regex("update-[0-9]+[.]apk")))
        return ParcelFileDescriptor.open(File(requireNotNull(context).cacheDir,"updates/$name"),ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun query(uri:Uri,p:Array<out String>?,s:String?,a:Array<out String>?,o:String?):Cursor?=null
    override fun insert(uri:Uri,v:ContentValues?):Uri?=null
    override fun delete(uri:Uri,s:String?,a:Array<out String>?)=0
    override fun update(uri:Uri,v:ContentValues?,s:String?,a:Array<out String>?)=0
}
