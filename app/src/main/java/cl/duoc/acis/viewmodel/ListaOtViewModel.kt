package cl.duoc.acis.viewmodel

import cl.duoc.acis.data.remote.Resultado
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cl.duoc.acis.model.EstadoOT
import cl.duoc.acis.model.OtConDetalle
import cl.duoc.acis.model.Rol
import cl.duoc.acis.repository.OrdenTrabajoRepository
import cl.duoc.acis.util.esHoy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** Un filtro de la lista: su nombre y qué estados incluye (null = todos). */
data class FiltroOt(val texto: String, val estados: Set<EstadoOT>?)

// OT que ya terminaron su trabajo: se ordenan de la más reciente a la más antigua
private val TERMINADAS = setOf(EstadoOT.CERRADA, EstadoOT.CONFORME, EstadoOT.CANCELADA)

/**
 * Orden de las listas de OT:
 * - primero las abiertas, de la más próxima a la más lejana (lo que hay que atender primero);
 * - después las terminadas, de la más reciente a la más antigua (el último trabajo arriba).
 * Las terminadas usan la hora del check-out si la tienen; si no (canceladas), la fecha programada.
 */
fun ordenarPorFecha(lista: List<OtConDetalle>): List<OtConDetalle> {
    val (terminadas, abiertas) = lista.partition { it.ot.estado in TERMINADAS }
    return abiertas.sortedBy { it.ot.fechaProgramada } +
            terminadas.sortedByDescending { it.ot.checkOutFechaHora ?: it.ot.fechaProgramada }
}

class ListaOtViewModel(
    private val repository: OrdenTrabajoRepository,
    usuarioId: Long,
    rol: Rol,
    localId: Long? = null,
    // Cada cuánto se piden los cambios al servidor (null = no se repite; se usa en las pruebas)
    private val cadaCuanto: Long? = 30_000L
) : ViewModel() {

    // ---- Sincronización con ms-ordenes ----
    // Aviso cuando no hay señal: la lista sigue mostrando la última copia guardada en Room
    private val _aviso = MutableStateFlow<String?>(null)
    val aviso: StateFlow<String?> = _aviso.asStateFlow()

    private val _sincronizando = MutableStateFlow(false)
    val sincronizando: StateFlow<Boolean> = _sincronizando.asStateFlow()

    init {
        refrescar()
        // Corrutina que se repite: trae lo que cambiaron otros usuarios y, de paso, mantiene despierto
        // el servidor gratuito. Se detiene sola al cerrar la pantalla (viewModelScope).
        val intervalo = cadaCuanto
        if (intervalo != null) viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(intervalo)
                if (!_sincronizando.value) {
                    val r = repository.sincronizar()
                    _aviso.value = (r as? Resultado.Error)?.let {
                        if (it.sinConexion) "Sin conexión: mostrando los datos guardados en el teléfono" else it.mensaje
                    }
                }
            }
        }
    }

    /** Pide las OT al servidor. La pantalla no cambia de código: sigue leyendo Room, que se actualiza solo. */
    fun refrescar() {
        if (_sincronizando.value) return
        viewModelScope.launch {
            _sincronizando.value = true
            val r = repository.sincronizar()
            _aviso.value = (r as? Resultado.Error)?.let {
                if (it.sinConexion) "Sin conexión: mostrando los datos guardados en el teléfono" else it.mensaje
            }
            _sincronizando.value = false
        }
    }

    // El técnico usa pestañas; el jefe, chips con más opciones
    val filtros: List<FiltroOt> = if (rol == Rol.CLIENTE) listOf(
        // El cliente solo distingue lo que sigue abierto de lo terminado
        FiltroOt("En curso", EstadoOT.entries.toSet() - setOf(EstadoOT.CONFORME, EstadoOT.CANCELADA)),
        FiltroOt("Terminadas", setOf(EstadoOT.CONFORME, EstadoOT.CANCELADA)),
    ) else if (rol == Rol.JEFE || rol == Rol.ADMIN) listOf(
        FiltroOt("Todas", null),
        FiltroOt("Sin asignar", setOf(EstadoOT.CREADA, EstadoOT.RECHAZADA, EstadoOT.VISITA_FALLIDA, EstadoOT.POSTERGADA)),
        FiltroOt("En curso", setOf(EstadoOT.ASIGNADA, EstadoOT.ACEPTADA, EstadoOT.EN_EJECUCION)),
        // Cerradas por el técnico que esperan la conformidad de la jefatura
        FiltroOt("Por revisar", setOf(EstadoOT.CERRADA)),
        FiltroOt("Cerradas", setOf(EstadoOT.CONFORME, EstadoOT.CANCELADA)),
    ) else listOf(
        FiltroOt("Pendientes", setOf(EstadoOT.ASIGNADA, EstadoOT.ACEPTADA)),
        FiltroOt("En ejecución", setOf(EstadoOT.EN_EJECUCION)),
        // Todo lo que ya salió de la agenda del técnico: cerradas y las que volvieron al jefe
        FiltroOt("Cerradas", setOf(EstadoOT.CERRADA, EstadoOT.CONFORME, EstadoOT.VISITA_FALLIDA, EstadoOT.RECHAZADA, EstadoOT.POSTERGADA, EstadoOT.CANCELADA)),
    )

    // Todas las OT del usuario. Es un Flow: si la base cambia, la lista se actualiza sola
    private val todas: StateFlow<List<OtConDetalle>> = repository.getParaUsuario(usuarioId, rol, localId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _filtroSeleccionado = MutableStateFlow(0)
    val filtroSeleccionado: StateFlow<Int> = _filtroSeleccionado.asStateFlow()

    /** Las OT que pasan el filtro elegido. */
    val otsFiltradas: StateFlow<List<OtConDetalle>> = combine(todas, _filtroSeleccionado) { lista, indice ->
        val estados = filtros[indice].estados
        ordenarPorFecha(if (estados == null) lista else lista.filter { it.ot.estado in estados })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Cuántas OT hay en cada filtro (el número al lado de cada pestaña o chip). */
    val conteos: StateFlow<List<Int>> = todas.map { lista ->
        filtros.map { filtro ->
            val estados = filtro.estados
            if (estados == null) lista.size else lista.count { it.ot.estado in estados }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), filtros.map { 0 })

    /**
     * Próxima visita del técnico: la que está en ejecución o, si no hay,
     * la siguiente de hoy (asignada o aceptada) según la hora programada.
     */
    val proximaVisita: StateFlow<OtConDetalle?> = todas.map { lista ->
        val deHoy = lista.filter { esHoy(it.ot.fechaProgramada) }
        deHoy.firstOrNull { it.ot.estado == EstadoOT.EN_EJECUCION }
            ?: deHoy.filter { it.ot.estado == EstadoOT.ASIGNADA || it.ot.estado == EstadoOT.ACEPTADA }
                .minByOrNull { it.ot.fechaProgramada }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun seleccionarFiltro(indice: Int) {
        _filtroSeleccionado.value = indice
    }
}
