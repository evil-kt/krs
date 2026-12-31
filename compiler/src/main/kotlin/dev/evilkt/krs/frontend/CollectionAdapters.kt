@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package dev.evilkt.krs.frontend

import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable

internal val abstractContainers = setOf("AbstractCollection","AbstractList","AbstractMap","AbstractSet",
    "AbstractMutableList","AbstractMutableCollection","AbstractMutableMap","AbstractMutableSet")

/** Recognize only a final, one-field forwarding implementation. Verify the
 * exact backing property, receiver, source argument order and result call
 * before using the backing collection's representation. */
internal fun forwardedStorage(c:IrClass):IrType? {
    val base=c.superTypes.singleOrNull { !it.isAny() } ?:return null
    val name=base.classOrNull?.owner?.fqNameWhenAvailable?.asString() ?:return null
    if(!name.startsWith("kotlin.collections.") || name.substringAfterLast('.') !in abstractContainers) return null
    if(c.modality!=Modality.FINAL||c.typeParameters.isNotEmpty())return null
    val ctor=c.declarations.filterIsInstance<IrConstructor>().singleOrNull() ?:return null
    val param=ctor.parameters.singleOrNull() ?:return null
    val expected=name.replace("Abstract","")
    if(param.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()!=expected)return null
    if((base as IrSimpleType).arguments!=(param.type as? IrSimpleType)?.arguments)return null
    val prop=c.declarations.filterIsInstance<IrProperty>().singleOrNull{!it.isFakeOverride && it.backingField!=null}?:return null
    val field=prop.backingField!!
    if(prop.isVar || (field.initializer?.expression as? IrGetValue)?.symbol!=param.symbol)return null
    fun read(e:IrExpression?,fn:IrSimpleFunction):Boolean {
        val target=when(e){
            is IrGetField -> if(e.symbol==field.symbol)e.receiver else null
            is IrCall -> if(e.symbol==prop.getter?.symbol)e.arguments.firstOrNull() else null
            else -> null
        }
        return (target as? IrGetValue)?.symbol==fn.parameters.firstOrNull()?.symbol
    }
    fun direct(fn:IrSimpleFunction):Boolean{
        if(fn.isFakeOverride)return true
        val body=when(val b=fn.body){
            is IrBlockBody->b.statements.singleOrNull()
            is IrExpressionBody->b.expression
            else->null
        }
        val op=(if(body is IrReturn)body.value else body) as? IrCall ?:return false
        if(op.symbol.owner.name!=fn.name || !read(op.arguments.firstOrNull(),fn))return false
        if(op.arguments.size!=fn.parameters.size)return false
        return op.arguments.drop(1).zip(fn.parameters.drop(1)).all{(a,b)->(a as? IrGetValue)?.symbol==b.symbol}
    }
    for(d in c.declarations)when(d){
        is IrConstructor->Unit
        is IrProperty->if(!d.isFakeOverride && d!=prop && (d.setter!=null || d.getter?.let(::direct)!=true))return null
        is IrSimpleFunction->if(!direct(d))return null
        else->return null
    }
    return param.type
}
