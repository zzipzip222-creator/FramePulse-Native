package id.framepulse.nativeopt.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import id.framepulse.nativeopt.R
import id.framepulse.nativeopt.system.InstalledAppItem

class AppListAdapter(
    private val onClick: (InstalledAppItem) -> Unit
) : RecyclerView.Adapter<AppListAdapter.VH>() {

    private var items: List<InstalledAppItem> = emptyList()

    fun submitList(newItems: List<InstalledAppItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_app_row, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.title.text = item.label
        holder.pkg.text = item.packageName
        holder.badge.visibility = if (item.isGame) View.VISIBLE else View.GONE
        if (item.icon != null) {
            holder.icon.setImageDrawable(item.icon)
        } else {
            holder.icon.setImageResource(R.drawable.ic_game_tab)
        }
        holder.itemView.setOnClickListener { onClick(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.ivAppIcon)
        val title: TextView = view.findViewById(R.id.tvAppLabel)
        val pkg: TextView = view.findViewById(R.id.tvAppPkg)
        val badge: TextView = view.findViewById(R.id.tvGameBadge)
    }
}
