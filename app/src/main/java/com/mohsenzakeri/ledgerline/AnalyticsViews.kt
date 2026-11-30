package com.mohsenzakeri.ledgerline

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import com.mohsenzakeri.ledgerline.data.*
import java.time.YearMonth

@Composable
fun AnalyticsViews(purchases: List<PurchaseEntity>, entries: List<ExpenseEntryEntity>, modifier: Modifier) {
    var tab by remember { mutableIntStateOf(0) }
    var month by remember { mutableStateOf(YearMonth.now()) }
    var year by remember { mutableIntStateOf(YearMonth.now().year) }
    var hidden by remember { mutableStateOf(setOf("wedding")) }
    val dates = purchases.associate { it.id to it.date.take(7) }
    val data = entries.filter { dates.containsKey(it.purchaseId) }.groupBy { dates.getValue(it.purchaseId) }
        .mapValues { (_, es) -> es.groupBy { it.category.trim().lowercase().ifBlank { "uncategorized" } }.mapValues { (_, rows) -> rows.sumOf { it.amount } } }
    val cats = data.values.flatMap { it.keys }.distinct().sorted()
    fun money(v: Double) = "$" + "%,.2f".format(v)
    fun sums(ms: List<String>) = cats.associateWith { k -> ms.sumOf { data[it]?.get(k) ?: 0.0 } }
    val now = YearMonth.now()
    val yearMonths = (1..12).map { YearMonth.of(year,it).toString() }
    val denominator = if (year == now.year) now.monthValue else 12
    val selected = if(tab==0) listOf(month.toString()) else yearMonths
    val totals = sums(selected)
    val colors = cats.mapIndexed { i,k -> k to Color.hsv((i*137.508f)%360f,0.75f,0.65f) }.toMap()
    LazyColumn(modifier=modifier, verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item { Text("Analytics", style=MaterialTheme.typography.headlineMedium) }
        item { TabRow(selectedTabIndex=tab) { listOf("Monthly","Yearly","Trends").forEachIndexed { i,t -> Tab(selected=tab==i,onClick={tab=i},text={Text(t)}) } } }
        item { Text("All time: "+money(entries.sumOf { it.amount })) }
        if(tab!=2) {
            item { Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.SpaceBetween, verticalAlignment=Alignment.CenterVertically) {
                TextButton(onClick={if(tab==0) month=month.minusMonths(1) else year--}) { Text("Previous") }
                Text(if(tab==0) month.toString() else year.toString(),style=MaterialTheme.typography.titleLarge)
                TextButton(onClick={if(tab==0) month=month.plusMonths(1) else year++}) { Text("Next") }
            } }
            item { Card { Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Text("Net spending"); Text(money(totals.values.sum()),style=MaterialTheme.typography.headlineMedium)
                if(tab==1) Text("Monthly average: "+money(totals.values.sum()/denominator)+" ("+denominator+" months)")
            } } }
            if(tab==1) item { Column { Text("Monthly totals",style=MaterialTheme.typography.titleLarge); yearMonths.forEach { m -> Row(Modifier.fillMaxWidth().padding(vertical=4.dp),horizontalArrangement=Arrangement.SpaceBetween) { Text(m);Text(money(data[m]?.values?.sum() ?: 0.0)) } } } }
            item { Text("By category",style=MaterialTheme.typography.titleLarge) }
            item { Column(verticalArrangement=Arrangement.spacedBy(8.dp)) { totals.entries.sortedByDescending { it.value }.filter { it.value!=0.0 || selected.any { m -> data[m]?.containsKey(it.key)==true } }.forEach { (k,v) ->
                Text(k.replaceFirstChar { it.titlecase() }+" · "+money(v)); if(tab==1) Text("Monthly average: "+money(v/denominator),style=MaterialTheme.typography.bodySmall)
            } } }
        } else {
            item { val excluded=data.keys.filter { m -> runCatching { kotlin.math.abs(YearMonth.parse(m).year-now.year)>20 }.getOrDefault(true) }; if(excluded.isNotEmpty()) Text("Trend chart excludes unusual dates: "+excluded.sorted().joinToString()+". Monthly and yearly totals retain them.") }
            item { Row { TextButton(onClick={hidden=emptySet()}) { Text("Select all") };TextButton(onClick={hidden=cats.toSet()}) { Text("Deselect all") } } }
            item {
                val validMonths=data.keys.filter { m -> runCatching { kotlin.math.abs(YearMonth.parse(m).year-now.year)<=20 }.getOrDefault(false) };val first=validMonths.minOrNull();val last=validMonths.maxOrNull()
                if(first==null || last==null || cats.all { it in hidden }) Text("No selected data") else {
                    val ms=generateSequence(YearMonth.parse(first)) { it.plusMonths(1) }.takeWhile { it<=YearMonth.parse(last) }.map { it.toString() }.toList()
                    val visible=cats.filter { it !in hidden }
                    var lo=0.0;var hi=1.0
                    for(k in visible) for(m in ms) { val v=data[m]?.get(k) ?: 0.0; if(v.isFinite()){lo=minOf(lo,v);hi=maxOf(hi,v)} }
                    Column(Modifier.horizontalScroll(rememberScrollState())) {
                        Canvas(Modifier.width(maxOf(340,ms.size*65+80).dp).height(300.dp)) {
                            val l=76.dp.toPx();val r=24.dp.toPx();val t=16.dp.toPx();val b=42.dp.toPx()
                            fun x(i:Int)=l+(size.width-l-r)*(if(ms.size==1) .5f else i.toFloat()/(ms.size-1))
                            fun y(v:Double)=t+((hi-v)/(hi-lo)).toFloat()*(size.height-t-b)
                            val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize=11.dp.toPx();color=android.graphics.Color.DKGRAY }
                            for(j in 0..4){val v=lo+(hi-lo)*j/4;drawLine(Color.LightGray,Offset(l,y(v)),Offset(size.width-r,y(v)));drawContext.canvas.nativeCanvas.drawText(money(v),0f,y(v),paint)}
                            drawLine(Color.Gray,Offset(l,y(0.0)),Offset(size.width-r,y(0.0)))
                            ms.forEachIndexed { i,m -> drawContext.canvas.nativeCanvas.drawText(m,x(i)-20.dp.toPx(),size.height-12.dp.toPx(),paint) }
                            visible.forEach { k -> val c=colors.getValue(k);ms.forEachIndexed { i,m -> val p=Offset(x(i),y(data[m]?.get(k) ?: 0.0));if(i>0)drawLine(c,Offset(x(i-1),y(data[ms[i-1]]?.get(k) ?: 0.0)),p,2.dp.toPx());drawCircle(c,3.dp.toPx(),p) } }
                        }
                    }
                }
            }
            item { Text("Categories ("+cats.count { it !in hidden }+" of "+cats.size+" selected)",style=MaterialTheme.typography.titleMedium) }
            items(cats.size) { i -> val k=cats[i]; Row(verticalAlignment=Alignment.CenterVertically) { Checkbox(checked=k !in hidden,onCheckedChange={checked -> hidden=if(checked) hidden-k else hidden+k});Text(k.replaceFirstChar { it.titlecase() },color=colors.getValue(k)) } }
        }
    }
}
