package controller

import (
	"github.com/gin-gonic/gin"

	"github.com/mhsanaei/3x-ui/v3/internal/sub"
)

// PanksVPN: API для админки PanksVPN.
//
// GET  /panel/api/panks/peers — адреса подписок соседних серверов;
// POST /panel/api/panks/peers {"peers":["https://…/sub/"]} — заменить список.
// Доступно только токену с полными правами (ограниченные токены отклоняет
// enforceTokenScope).
func NewPanksController(g *gin.RouterGroup) {
	g.GET("/peers", func(c *gin.Context) {
		jsonObj(c, gin.H{"peers": sub.PanksPeerURLs()}, nil)
	})
	g.POST("/peers", func(c *gin.Context) {
		var req struct {
			Peers []string `json:"peers"`
		}
		if err := c.ShouldBindJSON(&req); err != nil {
			jsonMsg(c, "некорректный запрос", err)
			return
		}
		if len(req.Peers) > 32 {
			req.Peers = req.Peers[:32]
		}
		saved, err := sub.SavePanksPeerURLs(req.Peers)
		jsonObj(c, gin.H{"peers": saved}, err)
	})
}
