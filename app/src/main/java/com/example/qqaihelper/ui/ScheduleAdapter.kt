package com.example.qqaihelper.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.qqaihelper.R
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ItemType
import com.google.android.material.chip.Chip
import java.text.DateFormat
import java.time.Instant
import java.util.Date

class ScheduleAdapter(
    private val onDoneChanged: (id: Long, done: Boolean) -> Unit,
    private val onItemSelected: ((Long, Boolean) -> Unit)? = null,
    private val onEventSelected: ((Long) -> Unit)? = null
) : ListAdapter<EventGroup, ScheduleAdapter.EventViewHolder>(EventDiff) {

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = getItem(position).event?.id ?: UNCATEGORIZED_ID

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EventViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_event, parent, false)
        return EventViewHolder(view, onDoneChanged, onItemSelected, onEventSelected)
    }

    override fun onBindViewHolder(holder: EventViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class EventViewHolder(
        view: View,
        onDoneChanged: (id: Long, done: Boolean) -> Unit,
        onItemSelected: ((Long, Boolean) -> Unit)?,
        private val onEventSelected: ((Long) -> Unit)?
    ) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.eventTitle)
        private val status: Chip = view.findViewById(R.id.eventStatus)
        private val summary: TextView = view.findViewById(R.id.eventSummary)
        private val itemsAdapter = ScheduleItemAdapter(onDoneChanged, onItemSelected)

        init {
            view.findViewById<RecyclerView>(R.id.eventItems).apply {
                layoutManager = LinearLayoutManager(view.context)
                adapter = itemsAdapter
                isNestedScrollingEnabled = false
            }
        }

        fun bind(group: EventGroup) {
            val event = group.event
            title.text = event?.title ?: itemView.context.getString(R.string.schedule_uncategorized)
            val openEvent = onEventSelected
            title.setOnClickListener(if (event != null && openEvent != null) View.OnClickListener {
                openEvent(event.id)
            } else null)
            title.isClickable = event != null && openEvent != null
            status.visibility = if (event == null) View.GONE else View.VISIBLE
            status.text = when (event?.status) {
                "active" -> itemView.context.getString(R.string.schedule_event_active)
                "archived" -> itemView.context.getString(R.string.schedule_event_archived)
                else -> event?.status.orEmpty()
            }
            summary.text = itemView.context.getString(
                R.string.schedule_event_summary,
                group.scheduleCount,
                group.taskCount,
                group.taskDoneCount
            )
            itemsAdapter.submitList(group.items)
        }
    }

    private object EventDiff : DiffUtil.ItemCallback<EventGroup>() {
        override fun areItemsTheSame(oldItem: EventGroup, newItem: EventGroup): Boolean =
            oldItem.event?.id == newItem.event?.id

        override fun areContentsTheSame(oldItem: EventGroup, newItem: EventGroup): Boolean =
            oldItem == newItem
    }

    private companion object {
        const val UNCATEGORIZED_ID = Long.MIN_VALUE
    }
}

internal class ScheduleItemAdapter(
    private val onDoneChanged: (id: Long, done: Boolean) -> Unit,
    private val onItemSelected: ((Long, Boolean) -> Unit)? = null
) : ListAdapter<Item, ScheduleItemAdapter.ItemViewHolder>(ItemDiff) {

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = getItem(position).id

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ItemViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_schedule, parent, false)
        return ItemViewHolder(view)
    }

    override fun onBindViewHolder(holder: ItemViewHolder, position: Int) {
        holder.bind(getItem(position), onDoneChanged, onItemSelected)
    }

    class ItemViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.scheduleItemTitle)
        private val due: TextView = view.findViewById(R.id.scheduleItemDue)
        private val dueRaw: TextView = view.findViewById(R.id.scheduleItemDueRaw)
        private val type: Chip = view.findViewById(R.id.scheduleItemType)
        private val done: CheckBox = view.findViewById(R.id.scheduleItemDone)
        private val inferred: Chip = view.findViewById(R.id.scheduleItemInferred)

        fun bind(item: Item, onDoneChanged: (id: Long, done: Boolean) -> Unit, onItemSelected: ((Long, Boolean) -> Unit)?) {
            itemView.setOnClickListener(onItemSelected?.let { openItem ->
                View.OnClickListener { openItem(item.id, false) }
            })
            itemView.isClickable = onItemSelected != null
            inferred.setOnClickListener(onItemSelected?.let { openItem ->
                View.OnClickListener { openItem(item.id, true) }
            })
            inferred.isClickable = onItemSelected != null
            title.text = item.title
            due.text = item.due?.let { text ->
                runCatching {
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                        .format(Date.from(Instant.parse(text)))
                }.getOrDefault(text)
            }.orEmpty()
            due.visibility = if (due.text.isEmpty()) View.GONE else View.VISIBLE
            type.setText(
                when (item.type) {
                    ItemType.SCHEDULE -> R.string.schedule_type_schedule
                    ItemType.TASK -> R.string.schedule_type_task
                    ItemType.MEMO -> R.string.schedule_type_memo
                }
            )
            done.setOnCheckedChangeListener(null)
            done.visibility = if (item.type == ItemType.TASK) View.VISIBLE else View.GONE
            done.isChecked = item.done
            done.setOnCheckedChangeListener { _, checked -> onDoneChanged(item.id, checked) }
            inferred.visibility = if (item.dueInferred) View.VISIBLE else View.GONE
            val original = item.dueRaw?.takeIf { item.dueInferred && it.isNotBlank() }
            dueRaw.text = original?.let { dueRaw.context.getString(R.string.item_edit_due_source, it) }.orEmpty()
            dueRaw.visibility = if (original == null) View.GONE else View.VISIBLE
        }
    }

    private object ItemDiff : DiffUtil.ItemCallback<Item>() {
        override fun areItemsTheSame(oldItem: Item, newItem: Item): Boolean = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: Item, newItem: Item): Boolean = oldItem == newItem
    }
}
